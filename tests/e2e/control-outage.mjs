// Deliberately stops the local Control Plane. Never point this at a shared deployment.
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { execFileSync } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";
import { ManagedAgentClient as Client } from "../../sdk/agent/typescript/dist/index.js";

const sql = (query) =>
  compose(
    "exec",
    "-T",
    "db",
    "psql",
    "-U",
    "managed_agents",
    "-d",
    "managed_agents",
    "-At",
    "-c",
    query,
  );
const compose = (...args) =>
  execFileSync("tools/managed-native.sh", args, {
    encoding: "utf8",
    timeout: 120000,
  }).trim();
const addr = compose("port", "gateway", "18080");
assert.match(addr, /^127\.0\.0\.1:\d+$/);
const url = "http://" + addr;
for (const name of [
  "model",
  "agent-service",
  "control-plane",
  "mq",
  "gateway",
]) {
  assert.ok(compose("ps", "--status", "running", "-q", name), name);
}
const until = async (fn, label, timeout = 45000) => {
  const start = Date.now();
  while (Date.now() - start < timeout) {
    const value = await fn();
    if (value) return value;
    await sleep(400);
  }
  throw new Error("Timeout waiting for " + label);
};
const connect = async (name, password) =>
  Client.connect(url, (await Client.login(url, name, password)).token);
const admin = await connect(
  process.env.CONTROL_PLANE_BOOTSTRAP_ADMIN,
  process.env.CONTROL_PLANE_BOOTSTRAP_PASSWORD,
);
const username = "offline-" + crypto.randomUUID().slice(0, 9),
  initialPassword = crypto.randomUUID();
const { user } = await admin.call("/api/admin/users", {
  username,
  initialPassword,
});
const home = mkdtempSync(join(tmpdir(), "agentrt-outage-"));
const cli = (...args) =>
  JSON.parse(
    execFileSync("tools/managed-native.sh", ["cli", "--json", ...args], {
      env: {
        PATH: process.env.PATH,
        HOME: process.env.HOME,
        AGENTRT_HOME: home,
        AGENTRT_URL: url,
      },
      input: args[0] === "login" ? initialPassword : undefined,
      timeout: 15000,
      encoding: "utf8",
    }),
  );
let stopped = false;
const resume = () => {
  compose("up", "-d", "--no-deps", "--wait", "control-plane");
  stopped = false;
};
const done = async (s, id) => {
  await until(
    async () => {
      const run = await s.run(id);
      assert(
        !["CANCELLED", "FAILED"].includes(run.status),
        id + " " + run.status,
      );
      return run.status === "SUCCEEDED";
    },
    "completion of " + id,
    90000,
  );
  return (await s.snapshot()).turns.find((t) => t.turnId === id);
};
try {
  const c = await connect(username, initialPassword);
  assert.ok(cli("login", "--user", username).authenticated);
  const second = await connect(username, initialPassword);
  const { agent, definition } = await c.ensurePersonalAgent({
    model: "fixture",
  });
  const { agent: fresh } = await c.createAgent({
    name: "Cold start",
    model: "fixture",
    system: "Reply concisely.",
  });
  assert.match(user.userId, /^[a-zA-Z0-9_-]+$/);
  assert.match(fresh.id, /^[a-f0-9-]{36}$/);
  const published = (id, version, mode = "private") => {
    const key = createHash("sha256")
      .update(JSON.stringify({ value: [user.userId, id, mode, 0] }))
      .digest("hex");
    return (
      sql(`select count(*) from durable.durable_parts d
      join durable.durable_records r on r.record_key='platform-revision:'||(d.payload::jsonb->>'digest')
      where d.record_key='platform:directory' and d.part_key='published:${key}' and d.payload::jsonb->>'version'='${version}'`) ===
      "1"
    );
  };
  await until(
    () =>
      published(fresh.id, 1) &&
      published(agent.id, definition.version, "shared"),
    "executable revisions before Session creation",
  );
  const controlSessions = () =>
    sql(
      `select count(*) from rt.dp_kv where ns_path='service-sessions' and value->'target'->>'id'='${fresh.id}'`,
    );
  assert.equal(controlSessions(), "0");
  assert.equal(
    sql(
      `select count(*) from cp.managed_session_index where agent_id='${fresh.id}'`,
    ),
    "0",
  );
  const create = (collaborative) =>
    c.createSession({ agentId: agent.id, collaborative });
  const normal = await create(false),
    memory = await create(false),
    shared = await create(true);
  const before = await normal.view();
  assert.match(shared.sessionId, /^[a-f0-9-]{36}$/);
  assert.match(user.userId, /^[a-zA-Z0-9_-]+$/);
  // Read-only checks use the real scope index and the consumer's committed store.
  await until(
    () =>
      sql(`select count(*) from cp.policy_targets p join durable.durable_parts d
    on d.part_key='policy:'||p.scope_id and d.record_key='platform:directory'
    where p.session_id='00000000-0000-0000-0000-000000000000' and convert_from(p.resource,'UTF8')::jsonb->'target'->>'id'='${agent.id}' and d.payload::jsonb->>'enabled'='true'`) >=
      2,
    "signed scope projection",
  );
  const receipts = () =>
    sql(
      `select count(*) from cp.durable_memory_receipts where owner_id='${user.userId}'`,
    );
  const old = second.open(shared.sessionId);
  const review = await old.submit("shared-review-probe");
  const approval = await until(
    async () => (await shared.snapshot()).interactions[0],
    "approval",
  );
  assert.equal(approval.turnId, review.turnId);
  await second.logout();
  await until(
    async () =>
      old.view().then(
        () => false,
        (e) => [401, 403].includes(e.status),
      ),
    "pushed login revocation",
  );
  const updated = await c.updateDefinition(agent.id, {
    ...definition,
    description: "new revision",
  });
  await until(
    async () =>
      (await normal.view()).latestAgentVersion === updated.definition.version,
    "pushed configuration",
  );
  assert.equal(
    (await normal.view()).definitionVersion,
    before.definitionVersion,
  );
  console.log(
    "A revoked login lost access, another login retained the same Turn. New release received, original definition pinned.",
  );
  await until(
    () => published(agent.id, updated.definition.version),
    "updated definition installed",
  );
  const prompt = "outage-inference-" + crypto.randomUUID();
  const running = await normal.submit(prompt);
  await until(
    () =>
      compose("logs", "--tail=40", "model").includes(
        "inference-start " + prompt,
      ),
    "model call",
  );
  stopped = true;
  compose("stop", "-t", "6", "control-plane");
  const down = Date.now();
  assert.equal(compose("ps", "--status", "running", "-q", "control-plane"), "");
  assert.equal((await fetch(url + "/api/v1/me/scope")).ok, false);
  const options = {
    agentId: fresh.id,
    title: "First offline",
    requestId: crypto.randomUUID(),
  };
  await assert.rejects(second.createSession(options), (e) =>
    [401, 403].includes(e.status),
  );
  const otherSpace = new Client(
    url,
    (await c.headers()).Authorization.slice(7),
    { tenant: c.space.tenant, name: "unrelated" },
  );
  await assert.rejects(
    otherSpace.createSession(options),
    (e) => e.status === 403,
  );
  const [first, retried, parallel] = await Promise.all([
    c.createSession(options),
    c.createSession(options),
    c.createSession({ agentId: fresh.id, title: "Parallel" }),
  ]);
  assert.equal(first.sessionId, retried.sessionId);
  assert.notEqual(first.sessionId, parallel.sessionId);
  assert.equal((await first.view()).resource.agentVersion, 1);
  assert.equal(
    (await (await create(false)).view()).resource.agentVersion,
    updated.definition.version,
  );
  await assert.rejects(
    c.createSession({ ...options, title: "Different" }),
    (e) => e.status === 409,
  );
  await assert.rejects(
    c.createSession({ agentId: crypto.randomUUID() }),
    (e) => e.status === 503,
  );
  const batch = await Promise.all([
    first.submit("first session"),
    parallel.submit("parallel session"),
  ]);
  assert.notEqual(batch[0].turnId, batch[1].turnId);
  for (const turn of await Promise.all([
    done(first, batch[0].turnId),
    done(parallel, batch[1].turnId),
  ]))
    assert.equal(turn.output, "Local model ready.");
  await parallel.rename("Offline update");
  await parallel.lifecycle("archived");
  await assert.rejects(
    parallel.submit("must be denied"),
    (e) => e.status === 403,
  );
  await parallel.lifecycle("active");
  assert.equal((await parallel.view()).lifecycle, "active");
  await parallel.lifecycle("archived");
  assert.equal((await parallel.view()).lifecycle, "archived");
  assert.equal(controlSessions(), "0");
  assert.equal(
    sql(
      `select count(*) from cp.managed_session_index where agent_id='${fresh.id}'`,
    ),
    "0",
  );
  console.log(
    "First Session created offline, duplicate coalesced; parallel Turns completed",
    batch.map((t) => t.turnId),
  );
  const write = await memory.submit("personal-memory-write");
  const pending = await until(
    async () =>
      (await memory.snapshot()).tools.find((t) => t.turnId === write.turnId),
    "memory intent",
  );
  assert.equal(
    (await done(normal, running.turnId)).output,
    "Inference completed",
  );
  console.log(
    "Control Plane stopped. In-flight inference completed",
    running.turnId,
  );
  assert.equal(receipts(), "0");
  if (process.env.AGENTRT_TEST_RESTART === "1") {
    compose("restart", "-t", "15", "agent-service");
    compose("up", "-d", "--no-deps", "--wait", "agent-service");
    console.log("Agent Service restarted with Control Plane still stopped");
  }
  await sleep(Math.max(0, 65000 - (Date.now() - down)));
  assert.equal(compose("ps", "--status", "running", "-q", "control-plane"), "");
  assert.equal((await c.createSession(options)).sessionId, first.sessionId);
  assert.equal((await first.run(batch[0].turnId)).status, "SUCCEEDED");
  assert.equal((await parallel.view()).lifecycle, "archived");
  const afterRestart = await c.createSession({
    agentId: fresh.id,
    title: "New after restart",
  });
  const afterTurn = await afterRestart.submit("restart");
  assert.equal(
    (await done(afterRestart, afterTurn.turnId)).output,
    "Local model ready.",
  );
  await assert.rejects(old.view(), (e) => [401, 403].includes(e.status));
  assert.equal(
    (await shared.snapshot()).interactions[0].interactionId,
    approval.interactionId,
  );
  await shared.approve(review.turnId, approval.interactionId, true);
  assert.equal((await done(shared, review.turnId)).output, "Review recorded");
  assert.equal(
    cli("status", "--session", normal.sessionId).sessionId,
    normal.sessionId,
  );
  const cursor = await normal.snapshot();
  const next = await normal.submit("durable-probe");
  let replayed = false;
  for await (const change of normal.watch({
    cursor: cursor.cursor,
    sequence: cursor.sequence,
    signal: AbortSignal.timeout(20000),
  })) {
    if (
      change.type === "committed" &&
      change.event.turnId === next.turnId &&
      change.event.type === "run.succeeded"
    ) {
      replayed = true;
      break;
    }
  }
  assert.ok(replayed);
  assert.equal((await done(normal, next.turnId)).output, "Local model ready.");
  const waiting = await memory.run(write.turnId);
  assert.equal(waiting.status, "WAITING");
  assert.equal(receipts(), "0");
  console.log(
    "Offline seconds",
    Math.round((Date.now() - down) / 1000),
    "approved",
    review.turnId,
    "new",
    next.turnId,
    "memory",
    write.turnId,
    waiting.status,
  );
  resume();
  await done(memory, write.turnId);
  await until(async () => {
    const page = await c.call("/api/v1/agents/" + fresh.id + "/session-index");
    return (
      page.data.length === 3 &&
      page.data.some(
        (v) =>
          v.id === parallel.sessionId &&
          v.status === "archived" &&
          v.title === "Offline update",
      ) &&
      page.data.some((v) => v.id === first.sessionId && v.status === "active")
    );
  }, "read-only management index catch-up");
  assert.equal(controlSessions(), "0");
  console.log(
    "Control Plane index caught up with all three Sessions, no CP admission rows.",
  );
  const effects = (await memory.snapshot()).tools.filter(
    (t) => t.turnId === write.turnId,
  );
  assert.equal(receipts(), "1");
  assert.equal(effects.length, 1);
  assert.ok(pending.executionId);
  assert.equal(effects[0].executionId, pending.executionId);
  assert.equal(effects[0].status, "succeeded");
  const saved = await c
    .memory(definition.defaultMemoryStoreIds[0])
    .get("notes/probe.md");
  assert.equal(saved.headVersion, 1);
  assert.equal(saved.content, "notebook-green-marker");
  console.log(
    "Resumed automatically. Same Turn",
    write.turnId,
    "one committed memory version.",
  );
} finally {
  if (stopped) resume();
  rmSync(home, { recursive: true, force: true });
  await admin.call(
    "/api/admin/users/" + user.userId,
    { version: user.version },
    undefined,
    undefined,
    "DELETE",
  );
}
