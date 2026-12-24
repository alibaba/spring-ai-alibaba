import { test } from "node:test";
import assert from "node:assert/strict";
import { suite, pg, completed, until, agent } from "./lab.mjs";
import { DurableRuntime } from "../../../runtime/core/dist/index.js";
import { openDatabase } from "../../../runtime/storage/dist/index.js";

test("M2 · two APIs, lost reply, approval race, JVM replacement and Spring AI re-entry", async (t) => {
  const database = await pg(t);
  const s = await suite(t, { database });
  const second = await s.node();
  const client = s.user(),
    other = s.user("alice", second.url);
  const session = await client.createSession({ agentId: "review" });
  const sid = session.sessionId;
  const command = { requestId: "req-17", maxModelCalls: 10 };
  const { turnId } = await session.submit("Build", command);
  assert.equal(
    (await other.open(sid).receipt(command.requestId)).result.turnId,
    turnId,
  );
  assert.equal((await other.open(sid).turn(turnId)).maxModelCalls, 10);
  assert.equal((await other.open(sid).submit("Build", command)).turnId, turnId);
  await assert.rejects(session.submit("Changed", command), {
    code: "CONFLICT",
  });
  await assert.rejects(s.user("eve").open(sid).snapshot(), {
    code: "NOT_FOUND",
  });
  await session.share("bob", "approver");
  const bob = s.user("bob", second.url).open(sid);
  assert.deepEqual(
    { ...(await bob.receipt(command.requestId)) },
    { found: false },
  );
  await assert.rejects(bob.submit("B"), { code: "FORBIDDEN" });
  const jvm = s.worker();
  const pending = await until(
    async () => (await bob.snapshot()).interactions[0],
  );
  s.mock.options.dropReceipt = true;
  s.mock.options.hold = true;
  const approvals = await Promise.allSettled([
    session.approve(turnId, pending.interactionId, true),
    bob.approve(turnId, pending.interactionId, true),
  ]);
  assert.equal(approvals.filter((r) => r.status === "fulfilled").length, 1);
  await until(() => s.mock.jobs.size);
  await s.stop(jvm);
  await s.stop(s.server.proc);
  s.mock.options.hold = false;
  const next = await s.node("all", s.server.n);
  assert.equal(next.url, s.server.url);
  await until(
    async () => (await bob.turn(turnId)).tools[0].status === "succeeded",
  );
  s.worker();
  const result = await completed(session, turnId);
  assert.equal(result.status, "succeeded");
  assert.equal(s.mock.jobs.size, 1);
  assert.equal([...s.mock.attempts.values()][0], 1);
  assert.equal(s.mock.prompts.length, 2);
  const tools = s.mock.prompts[1].messages.filter((m) => m.role === "tool");
  assert.equal(tools.length, 1);
  assert.equal(tools[0].tool_call_id, result.tools[0].callId);
  assert.match(tools[0].content, /artifact-/);
  const graph = await session.graph(turnId);
  assert.ok(new Set(graph.steps.map((x) => x.run_id)).size >= 2);
  assert.equal(graph.steps.filter((x) => x.kind === "apply").length, 1);
});

for (const [type, stream] of [
  ["spring", true],
  ["typescript", true],
  ["typescript", false],
]) {
  test(type + " parallel same-name calls, streaming=" + stream, async (t) => {
    const s = await suite(t);
    s.mock.options.calls = ["build", "build"];
    const session = await s
      .user()
      .createSession({ agentId: type === "spring" ? "default" : "ts" });
    const { turnId } = await session.submit("two tools");
    const proc = s.worker(type, stream);
    const turn = await completed(session, turnId);
    assert.equal(turn.status, "succeeded", proc.logs);
    assert.equal(s.mock.jobs.size, 2);
    const received = s.mock.prompts
      .at(-1)
      .messages.filter((m) => m.role === "tool");
    assert.equal(received.length, 2);
    assert.equal(new Set(received.map((x) => x.tool_call_id)).size, 2);
  });
}

test("M3 · durable Hands receipt survives device restart and preserves binding", async (t) => {
  const def = agent("files", "typescript");
  def.tools[0] = {
    ...def.tools[0],
    target: "desktop",
    route: "hands",
    name: "list_files",
    workspace: "project",
  };
  const s = await suite(t, { extra: [def] });
  const { writeFileSync } = await import("node:fs");
  const config = s.dir + "/hands.json";
  writeFileSync(
    config,
    JSON.stringify({
      workspace: "project",
      root: "examples/runtime",
      subjects: ["alice"],
      state: s.dir + "/device",
      tools: { list_files: { type: "list_files" } },
    }),
  );
  s.mock.options.calls = ["list_files"];
  s.worker("typescript");
  const session = await s.user().createSession({ agentId: "files" });
  const { turnId } = await session.submit("what files?");
  await until(async () => (await session.turn(turnId)).status === "waiting");
  const run = () =>
    s.host("node", ["workers/hands/dist/index.js"], {
      AGENTRT_HANDS_TOKEN: s.tokens.desk,
      AGENTRT_HANDS_CONFIG: config,
      AGENTRT_URL: s.server.url,
    });
  const first = run();
  const turn = await completed(session, turnId);
  assert.equal(turn.status, "succeeded");
  await s.stop(first);
  run();
  assert.ok(turn.tools[0].result.some((f) => f.name === "hands.json"));
  assert.equal(turn.tools[0].status, "succeeded");
});

for (const type of ["spring", "typescript"]) {
  test(
    type +
      " · runtime model proxy and reuse of original retrieval after broken stream",
    async (t) => {
      const def = agent(
        "research",
        type === "spring" ? "spring-ai" : "typescript",
      );
      def.metadata = { knowledge: [{ name: "docs", revision: 1 }] };
      const s = await suite(t, { extra: [def] });
      const session = await s.user().createSession({ agentId: "research" });
      s.mock.options.dropModel = true;
      s.mock.options.calls = [];
      const host = s.worker(type, true, true);
      const r = await session.submit("consult reference");
      const turn = await completed(session, r.turnId);
      assert.equal(turn.status, "succeeded", host.logs);
      assert.equal(turn.output, "Hello");
      assert.equal(s.mock.options.searches, 1);
      assert.equal(s.mock.prompts.length, 2);
      assert.deepEqual(s.mock.prompts[0].messages, s.mock.prompts[1].messages);
      assert.match(JSON.stringify(s.mock.prompts[1]), /policy-1/);
      assert.ok(!("agentrtLease" in s.mock.prompts[0]));
    },
  );
}
for (const type of ["spring", "typescript"]) {
  test(
    type +
      " · trim whole turns without orphaning tool responses or losing history",
    async (t) => {
      const agentDef = agent(
        "short",
        type === "spring" ? "spring-ai" : "typescript",
      );
      agentDef.historyTurns = 1;
      const s = await suite(t, { extra: [agentDef] });
      const session = await s.user().createSession({ agentId: "short" });
      s.mock.options.latency = 1;
      s.worker(type);
      for (const input of ["first-user", "second-user", "third-user"]) {
        const { turnId } = await session.submit(input);
        assert.equal((await completed(session, turnId)).status, "succeeded");
      }
      const last = s.mock.prompts.at(-1).messages;
      assert.deepEqual(
        last.map((x) => x.role),
        [
          "system",
          "user",
          "assistant",
          "tool",
          "assistant",
          "user",
          "assistant",
          "tool",
        ],
      );
      assert.equal(last[1].content, "second-user");
      assert.equal(last[5].content, "third-user");
      assert.equal((await session.snapshot()).turns.length, 3);
      const usage = await session.request("usage", { threadId: "main" });
      assert.equal(usage.toolCalls, 3);
      assert.equal(usage.modelAttempts, 6);
    },
  );
}

test("Independent Runtime replicas partition dispatch and share Worker capacity and drain state", async (t) => {
  const url = await pg(t);
  const definition = {
    id: "default",
    harness: "probe",
    stateVersion: "1",
    version: "v1",
    instructions: "",
    tools: [],
  };
  const make = async () =>
    new DurableRuntime(
      await openDatabase(url),
      [definition],
      30000,
      false,
      undefined,
      { harness: "probe", target: "desk" },
    );
  const a = await make(),
    b = await make();
  try {
    const user = { kind: "user", tenant: "team", subject: "user" };
    const worker = {
      ...user,
      kind: "worker",
      subject: "pool",
      dispatch: "rocketmq",
    };
    const relay = { ...user, kind: "relay" };
    const admin = { ...user, kind: "admin" };
    const profile = {
      instanceId: "a",
      capacity: 2,
      harness: "probe",
      stateVersion: "1",
      version: "1",
    };
    await a.call(worker, "worker", "presence", profile);
    await Promise.all(
      Array.from({ length: 10 }, async (_, i) => {
        const sessionId = "session-" + i;
        await a.call(user, "session", "create", { sessionId });
        await a.call(user, "session", "submit", {
          sessionId,
          requestId: "submit",
          input: "work",
        });
      }),
    );
    const pages = await Promise.all(
      [a, b].map((rt) => rt.call(relay, "admin", "poll", { limit: 5 })),
    );
    const hints = pages.flatMap((p) => p.items.map((item) => item.hint));
    assert.equal(hints.length, 10);
    assert.equal(new Set(hints.map((h) => h.dispatchId)).size, 10);
    const results = await Promise.all(
      hints.map((hint, i) =>
        (i % 2 ? a : b).call(worker, "worker", "claim", {
          ...profile,
          ...hint,
        }),
      ),
    );
    const accepted = results.filter((r) => r.work);
    assert.equal(accepted.length, 2);
    assert.equal(results.filter((r) => r.unavailable).length, 8);
    const list = async () =>
      (await b.call(admin, "admin", "workers")).instances;
    assert.equal((await list())[0].busy, 2);
    await a.call(admin, "admin", "drain", {
      subject: "pool",
      instanceId: "a",
      enabled: true,
    });
    assert.equal((await list())[0].draining, true);
    for (const { work } of accepted) {
      await b.call(worker, "worker", "commit", {
        ...work,
        kind: "complete",
        text: "done",
        commitId: "complete",
        checkpoint: {},
      });
      const diag = await a.call(admin, "admin", "diagnostics", {
        sessionId: work.sessionId,
        turnId: work.turnId,
      });
      assert.equal(
        diag.events.find((e) => e.type === "turn.claimed").instanceId,
        "a",
      );
      assert.equal(diag.status, "succeeded");
    }
    assert.equal((await list())[0].free, 0);
    const hint = hints[results.findIndex((r) => r.unavailable)];
    assert.ok(
      (await b.call(worker, "worker", "claim", { ...profile, ...hint }))
        .unavailable,
    );
    await b.call(worker, "worker", "presence", { ...profile, instanceId: "b" });
    assert.ok(
      (
        await a.call(worker, "worker", "claim", {
          ...profile,
          ...hint,
          instanceId: "b",
        })
      ).work,
    );
  } finally {
    await Promise.all([a.close(), b.close()]);
  }
});
