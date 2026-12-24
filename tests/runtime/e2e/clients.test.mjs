import { test } from "node:test";
import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { createInterface } from "node:readline";
import { suite, pg, until } from "./lab.mjs";

test(
  "CLI starts, a second SDK client approves, ACP continues and cancels",
  { timeout: 95000 },
  async (t) => {
    const s = await suite(t, { database: await pg(t) });
    const env = {
      AGENTRT_URL: s.server.url,
      AGENTRT_MODE: "local",
      AGENTRT_TOKEN: s.tokens.alice,
      AGENTRT_HOME: s.dir,
    };
    const cli = async (...args) =>
      JSON.parse(
        (
          await promisify(execFile)(
            "node",
            [
              "clients/cli/dist/index.js",
              "--json",
              "--agent",
              "review",
              ...args,
            ],
            { env: { ...process.env, ...env }, timeout: 10000 },
          )
        ).stdout,
      );
    const { sessionId } = await cli("new", "跨端任务");
    await cli("share", "bob", "approver");
    const receipt = await cli("send", "构建当前工作区", "--request", "first");
    const owner = s.user().open(sessionId);
    assert.equal(receipt.sessionId, sessionId);
    const worker = s.worker();
    const reviewer=s.user("bob").open(sessionId);
    const request=await until(async()=> (await reviewer.snapshot()).interactions[0]);
    await s.stop(worker);
    await reviewer.approve(receipt.turnId,request.interactionId,true);
    await until(
      async () =>
        (await owner.turn(receipt.turnId)).tools[0]?.status === "succeeded",
    );
    s.worker();
    await until(async()=>(await owner.turn(receipt.turnId)).status==="succeeded");
    assert.equal((await cli("turn", receipt.turnId)).status, "succeeded");
    assert.equal((await cli("status", "--window", "1")).windowSize, 1);
    assert.equal(s.mock.jobs.size, 1);
    const ide = s.host("node", ["clients/acp/dist/index.js"], env);
    const lines = createInterface({ input: ide.stdout });
    const received = [];
    lines.on("line", (line) => received.push(JSON.parse(line)));
    const send = (id, method, params) =>
      ide.stdin.write(
        JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n",
      );
    const result = async (id) => {
      const r = await until(() => received.find((m) => m.id === id));
      assert.equal(r.error, undefined, JSON.stringify(r.error));
      return r.result;
    };
    send(1, "initialize", { protocolVersion: 1 });
    assert.equal((await result(1)).agentCapabilities.loadSession, true);
    send(2, "session/load", { sessionId, cwd: s.dir, mcpServers: [] });
    await result(2);
    assert.ok(
      received.some((m) =>
        m.params?.update?.content?.text?.includes("artifact-"),
      ),
    );
    send(3, "session/prompt", {
      sessionId,
      prompt: [{ type: "text", text: "second" }],
    });
    const pending = await until(() =>
      received.find((m) => m.method === "session/request_permission"),
    );
    assert.equal(pending.params.sessionId, sessionId);
    send(undefined, "session/cancel", { sessionId });
    assert.equal((await result(3)).stopReason, "cancelled");
    assert.equal(s.mock.jobs.size, 1);
  },
);
