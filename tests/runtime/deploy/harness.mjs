import test from "node:test";
import assert from "node:assert/strict";
import { agent, suite, completed, until } from "../e2e/lab.mjs";

for (const harness of [
  "agentscope-harness",
  "agentscope",
  "spring-ai",
  "typescript",
]) {
  test(
    harness + " recovers two parallel operations after Worker death",
    async (t) => {
      const s = await suite(t, { extra: [agent("parallel", harness)] });
      const start = () => {
        if (!harness.startsWith("agentscope"))
          return s.worker(harness === "spring-ai" ? "spring" : harness);
        return s.host(
          "java",
          ["-jar", "workers/agent/agentscope/target/agentscope-worker-0.1.0.jar"],
          {
            AGENTRT_URL: s.server.url,
            AGENTRT_TOKEN: s.tokens.spring,
            AGENTRT_MODEL: "fixture",
            AGENTRT_HARNESS: harness,
            AGENTRT_WORKSPACE: s.dir,
            OPENAI_API_KEY: "test",
            OPENAI_BASE_URL: s.mock.url + "/v1",
          },
        );
      };
      const session = await s.user().createSession({ agentId: "parallel" });
      Object.assign(s.mock.options, {
        calls: ["build", "build"],
        hold: true,
        dropReceipt: true,
      });
      const { turnId } = await session.submit("two calls");
      const first = start();
      try {
        await until(
          async () =>
            s.mock.jobs.size === 2 ||
            first.exitCode !== null ||
            (await session.turn(turnId)).status === "failed",
        );
        assert.equal(s.mock.jobs.size, 2, first.logs);
        await s.stop(first);
        s.mock.options.hold = false;
        await until(
          async () =>
            (await session.turn(turnId)).tools.filter(
              (t) => t.status === "succeeded",
            ).length === 2,
        );
        const replacement = start();
        const turn = await completed(session, turnId);
        assert.equal(turn.status, "succeeded", replacement.logs);
        assert.deepEqual([...s.mock.attempts.values()], [1, 1]);
        assert.equal(s.mock.prompts.length, 2);
        const results = s.mock.prompts[1].messages.filter(
          (m) => m.role === "tool",
        );
        assert.deepEqual(
          results.map((m) => m.tool_call_id),
          ["call-1-0", "call-1-1"],
        );
        assert.equal(
          (await session.graph(turnId)).steps.filter(
            (step) => step.kind === "apply",
          ).length,
          1,
        );
      } catch (e) {
        t.diagnostic(first.logs.slice(-1500));
        t.diagnostic(JSON.stringify(await session.turn(turnId)).slice(-650));
        throw e;
      }
    },
  );
}
