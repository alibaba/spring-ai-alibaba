import { test } from "node:test";
import assert from "node:assert/strict";
import { suite, pg, completed, until, agent } from "./lab.mjs";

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
