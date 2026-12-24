import { test } from "node:test";
import assert from "node:assert/strict";
import { agent, suite, port, address, completed, until } from "../e2e/lab.mjs";
import { resolve } from "node:path";
// Using a configured provider requires explicit opt-in, never ambient OpenAI settings.
const external = process.env.AGENTRT_BENCH_PROVIDER === "configured";
test(
  (external ? "Configured" : "CPU") + " inference through Spring AI",
  async (t) => {
    let endpoint, token, name;
    if (external) {
      const url = new URL(process.env.AGENTRT_BENCH_URL);
      assert.ok(
        url.protocol === "https:" ||
          (url.protocol === "http:" &&
            ["localhost", "127.0.0.1"].includes(url.hostname)),
      );
      assert.ok(!url.username && !url.password && !url.search && !url.hash);
      endpoint = url.href.replace(/\/$/, "");
      token = process.env.AGENTRT_BENCH_KEY;
      name = process.env.AGENTRT_BENCH_MODEL;
      assert.ok(name && token, "Configure AGENTRT_BENCH_MODEL and AGENTRT_BENCH_KEY");
      delete process.env.AGENTRT_BENCH_KEY;
    }
    const def = agent("local");
    def.tools = [];
    def.maxAttempts = 1;
    def.instructions = "You are a helpful assistant. Give one short answer.";
    const s = await suite(t, { extra: [def], lease: 15000, connectors: false });
    if (!external) {
      const n = await port();
      const model = s.host(
        "python3",
        [
          "tests/runtime/bench/local_model.py",
          process.env.AGENTRT_MODEL_DIR ?? ".artifacts/llm/model",
          String(n),
        ],
        {
          PYTHONPATH: resolve(
            process.env.AGENTRT_MODEL_LIB ?? ".artifacts/llm/lib",
          ),
          HF_HOME: s.dir,
          HF_HUB_OFFLINE: "1",
          TRANSFORMERS_OFFLINE: "1",
          PYTHONDONTWRITEBYTECODE: "1",
          TOKENIZERS_PARALLELISM: "false",
        },
      );
      await until(() => model.logs.includes("Model ready"), 100000);
      endpoint = address(n) + "/v1";
      token = "unused";
      name = "local-smollm";
    }
    const session = await s.user().createSession({ agentId: "local" });
    const { turnId } = await session.submit(
      "What is the capital of France? Reply with only the city name.",
    );
    s.host(
      "java",
      ["-jar", "workers/agent/spring-ai/target/spring-ai-worker-0.1.0.jar"],
      {
        AGENTRT_URL: s.server.url,
        AGENTRT_TOKEN: s.tokens.spring,
        AGENTRT_STREAM: "false",
        OPENAI_BASE_URL: endpoint,
        OPENAI_API_KEY: token,
        AGENTRT_MODEL: name,
        AGENTRT_MODEL_PROXY: "false",
      },
    );
    const answer = await completed(session, turnId, 120000);
    assert.equal(answer.status, "succeeded");
    assert.ok(answer.output.trim());
    assert.equal(answer.modelCalls, 1);
    assert.equal(s.mock.prompts.length, 0);
    if (!external)
      console.log("Local provider returned", answer.output.slice(0, 180));
  },
);
