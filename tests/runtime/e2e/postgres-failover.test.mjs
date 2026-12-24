import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { connect, createServer } from "node:net";
import { test } from "node:test";
import { completed, suite, until } from "./lab.mjs";

// Two disposable PostgreSQL instances behind one stable writer address.
// Fence the old primary before promotion. No external DB, volumes or credentials.
async function replicaPair(t) {
  const password = randomUUID();
  const docker = (...args) =>
    execFileSync("docker", args, {
      encoding: "utf8",
      timeout: 60000,
      stdio: "pipe",
      env: {
        ...process.env,
        POSTGRES_PASSWORD: password,
        PGPASSWORD: password,
      },
    }).trim();
  const network = docker("network", "create", "agentrt-pg-" + randomUUID());
  const containers = [];
  const sockets = new Set();
  let writer;
  const proxy = createServer((socket) => {
    sockets.add(socket);
    const pg = connect(writer, "127.0.0.1");
    socket.on("error", () => socket.destroy());
    pg.on("error", () => socket.destroy());
    socket.on("close", () => {
      sockets.delete(socket);
      pg.destroy();
    });
    socket.pipe(pg).pipe(socket);
  });
  t.after(() => {
    proxy.close();
    for (const socket of sockets) socket.destroy();
    try {
      if (containers.length) docker("rm", "-fv", ...containers);
    } finally {
      docker("network", "rm", network);
    }
  });
  const start = (...args) => {
    const id = docker(
      "run",
      "-d",
      "--network",
      network,
      "--cpus=1",
      "--memory=768m",
      "-p",
      "127.0.0.1::5432",
      ...args,
    );
    containers.push(id);
    return id;
  };
  const port = (id) => Number(docker("port", id, "5432/tcp").split(":").at(-1));
  const sql = (id, query) =>
    docker(
      "exec",
      "-u",
      "postgres",
      id,
      "psql",
      "-XAt",
      "-v",
      "ON_ERROR_STOP=1",
      "-d",
      "postgres",
      "-c",
      query,
    );
  const image = "postgres:17-alpine";
  const primary = start(
    "--network-alias",
    "primary",
    "-e",
    "POSTGRES_PASSWORD",
    image,
  );
  await until(() => {
    docker("exec", primary, "pg_isready", "-h", "127.0.0.1", "-U", "postgres");
    return true;
  }, 30000);
  docker(
    "exec",
    "-u",
    "postgres",
    primary,
    "sh",
    "-ec",
    'echo "host replication postgres samenet scram-sha-256" >> "$PGDATA/pg_hba.conf"',
  );
  sql(primary, "SELECT pg_reload_conf()");
  const replica = start(
    "-u",
    "postgres",
    "-e",
    "PGPASSWORD",
    image,
    "sh",
    "-ec",
    'pg_basebackup -D /tmp/standby -R -X stream -c fast -d "host=primary user=postgres application_name=agentrt_replica" && exec postgres -D /tmp/standby',
  );
  await until(() => sql(replica, "SELECT pg_is_in_recovery()") === "t", 30000);
  sql(primary, "ALTER SYSTEM SET synchronous_standby_names='agentrt_replica'");
  sql(primary, "ALTER SYSTEM SET synchronous_commit='remote_apply'");
  sql(primary, "SELECT pg_reload_conf()");
  await until(
    () =>
      sql(
        primary,
        "SELECT sync_state FROM pg_stat_replication WHERE state='streaming' AND application_name='agentrt_replica'",
      ) === "sync",
  );
  assert.equal(sql(primary, "SHOW synchronous_commit"), "remote_apply");
  writer = port(primary);
  proxy.listen(0, "127.0.0.1");
  await once(proxy, "listening");
  return {
    url:
      "postgres://postgres:" +
      password +
      "@127.0.0.1:" +
      proxy.address().port +
      "/postgres",
    losePrimary() {
      docker("kill", primary);
      assert.equal(
        docker("inspect", "-f", "{{.State.Running}}", primary),
        "false",
      );
      writer = port(replica);
      for (const socket of sockets) socket.destroy();
      assert.equal(sql(replica, "SELECT pg_is_in_recovery()"), "t");
    },
    promote() {
      assert.equal(sql(replica, "SELECT pg_promote(true, 10)"), "t");
      assert.equal(sql(replica, "SELECT pg_is_in_recovery()"), "f");
    },
  };
}

test("a synchronous PostgreSQL replica resumes the accepted tool without a second submission", async (t) => {
  const pair = await replicaPair(t);
  const s = await suite(t, { database: pair.url, split: true, lease: 4000 });
  const session = await s.user().createSession({ agentId: "review" });
  const submit = () => session.submit("Build", { requestId: "original" });
  const first = await submit();
  s.mock.options.hold = true;
  s.mock.options.dropReceipt = true;
  const agent = s.worker();
  const pending = await until(
    async () => (await session.snapshot()).interactions[0],
  );
  await session.approve(first.turnId, pending.interactionId, true);
  const job = await until(() => [...s.mock.jobs.values()][0]);
  assert.equal(job.status, "running");
  const prefix = await session.events({ cursor: first.cursor });
  assert.ok(prefix.events.length);
  const hosts = [s.server, s.coordinator];
  const status = async (path) =>
    Promise.all(
      hosts.map(
        async ({ url }) =>
          (await fetch(url + path, { signal: AbortSignal.timeout(3000) }))
            .status,
      ),
    );
  const started = Date.now();
  pair.losePrimary();
  assert.deepEqual(await status("/healthz"), [200, 200]);
  const standby = await status("/readyz");
  t.diagnostic("Standby readiness (session, execution): " + standby);
  assert.deepEqual(standby, [503, 503]);
  await assert.rejects(session.receipt("original"), {
    code: "UNAVAILABLE",
    status: 503,
  });
  await assert.rejects(
    session.submit("Unavailable", { requestId: "offline" }),
    { code: "UNAVAILABLE", status: 503 },
  );
  const now = Date.now();
  pair.promote();
  await until(async () =>
    (await status("/readyz")).every((code) => code === 200),
  );
  assert.equal((await session.receipt("offline")).found, false);
  assert.deepEqual((await session.receipt("original")).result, first);
  assert.deepEqual(await submit(), first);
  s.mock.options.hold = false;
  const result = await completed(session, first.turnId);
  const elapsedMs = Date.now() - now;
  const totalMs = Date.now() - started;
  assert.equal(result.status, "succeeded");
  assert.ok(elapsedMs < 30000);
  assert.equal(result.tools[0].executionId, job.executionId);
  assert.deepEqual([...s.mock.attempts], [[job.executionId, 1]]);
  assert.equal(s.mock.prompts.length, 2);
  assert.equal(
    s.mock.prompts[1].messages.filter((m) => m.role === "tool").length,
    1,
  );
  assert.equal(
    (await session.graph(first.turnId)).steps.filter(
      (step) => step.kind === "apply",
    ).length,
    1,
  );
  const tail = await session.events({ cursor: prefix.cursor });
  assert.ok(tail.events.length);
  const all = await session.events({ cursor: first.cursor });
  assert.deepEqual([...prefix.events, ...tail.events], all.events);
  assert.equal(new Set(all.events.map((e) => e.seq)).size, all.events.length);
  for (const p of [agent, s.server.proc, s.coordinator.proc]) {
    assert.equal(p.exitCode, null);
    assert.equal(p.signalCode, null);
  }
  t.diagnostic(
    JSON.stringify({
      turnId: first.turnId,
      executionId: job.executionId,
      elapsedMs,
      totalMs,
      events: all.events.length,
      modelRequests: s.mock.prompts.length,
      toolSubmissions: s.mock.attempts.get(job.executionId),
    }),
  );
});
