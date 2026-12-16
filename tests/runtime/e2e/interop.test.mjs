import { openDatabase } from "../../../runtime/storage/dist/index.js";
import { decode, VERSION } from "../../../runtime/protocol/dist/index.js";
import { test } from "node:test";
import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { delimiter } from "node:path";
import { writeFileSync } from "node:fs";
import { AgentWorker, defineProgram } from "../../../sdk/adapter/typescript/dist/index.js";
import { AgentClient } from "../../../sdk/agent/runtime-ts/dist/index.js";
import { suite, pg, completed, agent, until } from "./lab.mjs";

test("Java and TypeScript share one command, recovery sequence and durable event cursor", async (t) => {
  const s = await suite(t);
  const session = await s.user().createSession({ agentId: "ts" });
  const java = async (mode) => {
    const { stdout } = await promisify(execFile)(
      "java",
      [
        "-cp",
        [
          "sdk/agent/runtime-java/target/test-classes",
          "workers/agent/spring-ai/target/spring-ai-worker-0.1.0.jar",
        ].join(delimiter),
        "com.alibaba.cloud.ai.durable.SessionTrace",
        s.server.url,
        session.sessionId,
        mode,
      ],
      { env: { ...process.env, SAA_TEST_TOKEN: s.tokens.alice } },
    );
    return decode(
      JSON.stringify({ version: VERSION, data: JSON.parse(stdout) }),
    );
  };
  const submitted = await session.submit("initial", {
    threadId: "main",
    requestId: "start",
  });
  const { turnId } = submitted;
  const claim = async () =>
    (
      await s.rpc("typescript", "worker", "claim", {
        harness: "typescript",
        stateVersion: "1",
      })
    ).work;
  const stale = await claim();
  const joined = await java("join");
  assert.deepEqual(joined.receipt, submitted);
  assert.deepEqual(
    joined.control,
    await session.control(turnId, "steer", {
      input: "additional",
      requestId: "update",
    }),
  );
  assert.equal(joined.page.cursor, joined.ack.cursor);
  assert.equal((await session.consume("results")).events.length, 0);
  await session.control(turnId, "pause");
  await session.control(turnId, "resume");
  const replacement = await claim();
  assert.notEqual(stale.runId, replacement.runId);
  const commit = (work) =>
    s.rpc("typescript", "worker", "commit", {
      ...work,
      kind: "complete",
      commitId: "finish",
      text: "finished",
      checkpoint: {},
      consumed: ["update"],
    });
  await assert.rejects(commit(stale), { code: "FENCED" });
  await commit(replacement);
  const page = await session.consume("results");
  const finished = await java("read");
  assert.deepEqual(finished.receipt, submitted);
  assert.deepEqual(finished.page, page);
  assert.deepEqual(finished.turn, await session.turn(turnId));
  assert.equal(finished.turn.status, "succeeded");
  assert.equal(finished.page.previous, joined.ack.cursor);
  assert.deepEqual(finished.history, await session.history());
  assert.deepEqual(
    finished.history.items.map((m) => m.text),
    ["initial", "additional", "finished"],
  );
  assert.equal((await session.consume("results")).events.length, 0);
});

for (const harness of ["typescript", "spring"]) {
  test(
    harness +
      " · inference continues in a separate process after the agent exits",
    async (t) => {
      const def = {
        ...agent("separate", harness === "spring" ? "spring-ai" : harness),
        modelExecution: "worker",
        tools: [],
      };
      const s = await suite(t, {
        extra: [def],
        connectors: false,
        lease: 4000,
      });
      s.mock.options.calls = [];
      const session = await s.user().createSession({ agentId: def.id });
      const { turnId } = await session.submit("original message");
      const first = s.worker(harness, true);
      await until(
        async () => (await session.turn(turnId)).reason === "model_worker",
      );
      assert.equal(s.mock.prompts.length, 0);
      await s.stop(first);
      const model = s.worker(harness, true, false, "model");
      await until(async () =>
        (await session.graph(turnId)).operations.some(
          (o) => o.kind === "model" && o.resultId && !o.appliedAt,
        ),
      );
      await s.stop(model);
      s.worker(harness, true);
      const final = await completed(session, turnId);
      assert.equal(final.status, "succeeded");
      assert.equal(s.mock.prompts.length, 1);
      const graph = await session.graph(turnId);
      assert.equal(
        graph.operations.filter((o) => o.kind === "model").length,
        1,
      );
      assert.equal(
        graph.operations.find((o) => o.kind === "model").attempts.length,
        1,
      );
    },
  );
}

test("PostgreSQL connection loss rejects new writes and restored credentials can recover the same session", async (t) => {
  const controls = {};
  const s = await suite(t, {
    database: await pg(t, controls),
    split: true,
    connectors: false,
  });
  const session = await s.user().createSession({ agentId: "ts" });
  const input = "once";
  const receipt = await session.submit(input, { requestId: "request" });
  controls.disconnect();
  try {
    await assert.rejects(
      session.submit("not accepted", { requestId: "offline" }),
      (e) => e.status >= 500,
    );
  } finally {
    controls.restore();
  }
  await until(async () => (await session.receipt("request")).found);
  assert.equal((await session.receipt("offline")).found, false);
  assert.deepEqual(
    await session.submit(input, { requestId: "request" }),
    receipt,
  );
  const nextToken = crypto.randomUUID();
  s.cfg.tokens[nextToken] = s.cfg.tokens[s.tokens.alice];
  delete s.cfg.tokens[s.tokens.alice];
  writeFileSync(s.dir + "/config.json", JSON.stringify(s.cfg));
  s.server.proc.kill("SIGHUP");
  const active = new AgentClient(s.server.url, nextToken).open(
    session.sessionId,
  );
  await until(async () => (await active.receipt("request")).found);
  await assert.rejects(session.snapshot(), (e) =>
    [401, 403].includes(e.status),
  );
  s.mock.options.calls = [];
  s.worker("typescript");
  assert.equal((await completed(active, receipt.turnId)).status, "succeeded");
  assert.equal((await active.runs()).items.length, 1);
  assert.equal(s.mock.prompts.length, 1);
});

test("a Runtime started before its Postgres endpoint becomes reachable can accept a session", async (t) => {
  const { createServer, connect } = await import("node:net");
  const { once } = await import("node:events");
  const target = new URL(await pg(t));
  const upstreamPort = Number(target.port);
  let attempts = 0;
  const proxy = createServer((socket) => {
    socket.on("error", () => {});
    if (++attempts === 1) {
      socket.destroy();
      return;
    }
    const upstream = connect(upstreamPort, target.hostname);
    upstream.on("error", () => socket.destroy());
    socket.on("close", () => upstream.destroy());
    socket.pipe(upstream).pipe(socket);
  });
  proxy.listen(0, "127.0.0.1");
  await once(proxy, "listening");
  t.after(() => {
    proxy.close();
  });
  target.port = String(proxy.address().port);
  const s = await suite(t, { database: target.href, connectors: false });
  assert.ok(attempts >= 2);
  assert.match(s.server.proc.logs, /PostgreSQL unavailable at startup/);
  const session = await s.user().createSession();
  const { turnId } = await session.submit("one");
  assert.equal((await session.turn(turnId)).status, "queued");
});

test("Java to TypeScript to Java resumes one portable program after runtime replacement", async (t) => {
  const definition = {
    ...agent("handoff", "portable"),
    tools: [{ name: "lookup", route: "callback", schema: { type: "object" } }],
  };
  const s = await suite(t, { extra: [definition], connectors: false });
  const session = await s.user().createSession({ agentId: "handoff" });
  const jvm = () =>
    s.host(
      "java",
      [
        "-cp",
        [
          "sdk/adapter/java/target/test-classes",
          "sdk/adapter/java/target/classes",
          "sdk/agent/runtime-java/target/classes",
          "workers/agent/spring-ai/target/spring-ai-worker-0.1.0.jar",
        ].join(delimiter),
        "com.alibaba.cloud.ai.durable.ProgramWorker",
        s.server.url,
      ],
      { SAA_TEST_TOKEN: s.tokens.spring },
    );
  const first = jvm();
  const { turnId } = await session.submit("doc", { requestId: "original" });
  const item = await until(
    async () => (await session.snapshot()).interactions[0],
  );
  assert.equal(item.turnId, turnId);
  await s.stop(first);
  await session.respond(turnId, item.interactionId, "found");
  const { handle } = defineProgram({
    definition,
    decode: (data) => data,
    *run(ctx) {
      ctx.state.started = (ctx.state.started ?? 0) + 1;
      ctx.publish({ op: "add", path: "/phase", value: "requested" });
      const item = yield* ctx.tool("lookup", "lookup", { id: ctx.input });
      ctx.publish({ op: "replace", path: "/phase", value: "review" });
      const answer = yield* ctx.wait("review", "go");
      ctx.publish({ op: "replace", path: "/phase", value: "done" });
      return [item.result, answer.value, ctx.state.started].join("/");
    },
  });
  const stop = new AbortController();
  const worker = new AgentWorker(
    s.server.url,
    s.tokens.typescript,
    "portable",
    "1",
    handle,
  );
  const running = worker.run(stop.signal);
  try {
    await until(async () => (await session.turn(turnId)).reason === "signal");
    assert.deepEqual(
      structuredClone((await session.snapshot()).threads[0].observable),
      {
        version: 2,
        value: { phase: "review" },
      },
    );
  } finally {
    stop.abort();
    await running;
  }
  await s.stop(s.server.proc);
  await s.node("all", s.server.n);
  await session.control(turnId, "signal", { key: "go", value: "ok" });
  jvm();
  const result = await completed(session, turnId);
  assert.equal(result.output, "found/ok/1");
  assert.equal((await session.receipt("original")).result.turnId, turnId);
  const { events } = await session.events();
  assert.equal(events.filter((e) => e.type === "tool.dispatched").length, 1);
  assert.equal(events.filter((e) => e.type === "tool.applied").length, 1);
  assert.deepEqual(
    events.filter((e) => e.type === "state.patch").map((e) => e.data.version),
    [1, 2, 3],
  );
  const states = session.watchState();
  try {
    assert.deepEqual((await states.next()).value, {
      version: 3,
      value: { phase: "done" },
    });
  } finally {
    await states.return();
  }
});

test("PostgreSQL upgrade routes an accepted turn by pinned agent before first claim", async (t) => {
  const database = await pg(t);
  const cfg = { database, extra: [agent("sibling")], connectors: false };
  const s = await suite(t, cfg);
  const old = await s.user().createSession({ agentId: "default" });
  const first = await old.submit("original");
  const sibling = await s.user().createSession({ agentId: "sibling" });
  const second = await sibling.submit("another");
  await s.stop(s.server.proc);
  // Recreate the preceding schema only inside this test's isolated database.
  const store = await openDatabase(database);
  try {
    await store.transact(async (tx) => {
      await tx.exec("DROP INDEX saa_route_agents");
      await tx.exec("ALTER TABLE saa_turn_routes DROP COLUMN agent_id");
    });
  } finally {
    await store.close();
  }
  const next = await s.node();
  const take = async (agentId) =>
    (
      await s.rpc(
        "spring",
        "worker",
        "claim",
        {
          harness: "spring-ai",
          agentId,
          stateVersion: "1",
          definitionVersion: "1",
        },
        next.url,
      )
    ).work;
  assert.equal((await take("sibling")).turnId, second.turnId);
  assert.equal((await take("default")).turnId, first.turnId);
});
