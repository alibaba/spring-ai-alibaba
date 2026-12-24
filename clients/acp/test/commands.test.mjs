import { test } from "node:test";
import assert from "node:assert/strict";
import { commands, command, revision } from "../dist/commands.js";

test("ACP discovers resumable user actions and binds confirmation to the loaded session", async () => {
  const calls = [];
  const session = {
    sessionId: "private",
    cloud: {},
    placement: async () => ({
      revision: 3,
      portable: true,
      tools: {},
      model: "test",
      harness: "pi",
      availableTools: ["read_file"],
      blockers: [],
      devices: [
        {
          deviceId: "desk",
          workspace: "work",
          tools: ["read_file"],
          modelEndpoint: "https://service.test",
          manifest: "1234",
          inference: true,
          confirmation: "internal",
        },
      ],
    }),
    configurePlacement: async (view, next, key) => {
      calls.push({ view, next, key });
      return { revision: 4 };
    },
    snapshot: async () => ({
      turns: [{ turnId: "existing", status: "running" }],
    }),
    steer: async (...args) => calls.push(args),
    share: async (...args) => calls.push(args),
  };
  const output = [];
  const run = (line, s = session) =>
    command(
      s,
      line,
      async (id) => {
        calls.push(id);
        return { stopReason: "end_turn" };
      },
      (m) => output.push(m),
    );
  assert.ok(commands.some((c) => c.name === "placement"));
  await run("/placement harness=desk read_file=desk");
  assert.match(output[0], /Cloud Agents.*private/s);
  assert.match(output[0], /https:\/\/service.test/);
  assert.doesNotMatch(output[0], /internal/);
  const confirm = output[0].match(/\/confirm-placement [\w-]+/)[0];
  await assert.rejects(run(confirm, { ...session }));
  assert.equal(calls.length, 0);
  await run(confirm);
  assert.equal(revision(session), 4);
  assert.deepEqual(calls[0].next, {
    harnessDevice: "desk",
    tools: { read_file: "desk" },
  });
  await assert.rejects(run(confirm));
  await assert.rejects(run("/placement harness=missing"));
  await run("/watch existing");
  await run("/steer existing inspect first");
  await run("/share alice approver");
  assert.deepEqual(calls.slice(1), [
    "existing",
    ["existing", "inspect first"],
    ["alice", "approver"],
  ]);
});

test("ACP loads a running task, advertises commands and follows the same Turn without submitting", async (t) => {
  const { suite, until } = await import("../../../tests/runtime/e2e/lab.mjs");
  const { createInterface } = await import("node:readline");
  const s = await suite(t);
  s.mock.options.calls = [];
  const user = await s.user().createSession({ agentId: "ts" });
  const { turnId } = await user.submit("original task");
  const child = s.host(process.execPath, ["clients/acp/dist/index.js"], {
    AGENTRT_MODE: "local",
    AGENTRT_HOME: s.dir,
    AGENTRT_TOKEN: s.tokens.alice,
    AGENTRT_URL: s.server.url,
  });
  const messages = [];
  createInterface({ input: child.stdout }).on("line", (line) =>
    messages.push(JSON.parse(line)),
  );
  const call = async (id, method, params) => {
    child.stdin.write(
      JSON.stringify({ jsonrpc: "2.0", method, id, params }) + "\n",
    );
    const reply = await until(() => messages.find((m) => m.id === id));
    assert.equal(reply.error, undefined);
    return reply.result;
  };
  const slash = (id, text) =>
    call(id, "session/prompt", {
      sessionId: user.sessionId,
      prompt: [{ type: "text", text }],
    });
  await call(1, "initialize", { protocolVersion: 1 });
  await call(2, "session/load", { sessionId: user.sessionId, mcpServers: [] });
  assert.ok(
    messages.some((m) =>
      m.params?.update.availableCommands?.some((c) => c.name === "watch"),
    ),
  );
  await slash(3, "/share bob viewer");
  await slash(4, "/members");
  assert.ok(
    messages.some((m) =>
      m.params?.update.content?.text?.includes("bob · viewer"),
    ),
  );
  await slash(5, "/placement");
  assert.ok(
    messages.some((m) =>
      m.params?.update.content?.text?.includes("Local App Server"),
    ),
  );
  const reply = slash(6, "/watch " + turnId);
  s.worker("typescript");
  assert.equal((await reply).stopReason, "end_turn");
  assert.deepEqual(
    (await user.snapshot()).turns.map((t) => t.turnId),
    [turnId],
  );
  assert.equal(s.mock.prompts.length, 1);
});
