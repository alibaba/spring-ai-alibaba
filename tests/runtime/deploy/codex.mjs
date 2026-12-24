import { respond } from "../e2e/responses.mjs";
import test from "node:test";
import { readFileSync } from "node:fs";
import { parseEnv } from "node:util";
import assert from "node:assert/strict";
import { once } from "node:events";
import { createServer } from "node:http";
import { spawnSync } from "node:child_process";
import { lab, completed, until, port, address } from "../e2e/lab.mjs";
import { AgentClient } from "../../../sdk/agent/runtime-ts/dist/index.js";

const binary = process.env.AGENTRT_CODEX_BIN ?? "codex";
const installed = spawnSync(binary, ["--version"]).status === 0;
test(
  "Codex Rust app-server calls an approved Durable tool and consumes result after restart",
  { skip: !installed && !process.env.AGENTRT_CODEX_BIN, timeout: 60000 },
  async (t) => {
    const l = lab(t),
      user = crypto.randomUUID(),
      worker = crypto.randomUUID(),
      api = await port();
    const prompts = [];
    const backend = createServer(async (req, res) => {
      if (!req.url.endsWith("/responses")) {
        res.writeHead(404);
        res.end();
        return;
      }
      let s = "";
      for await (const chunk of req) s += chunk;
      const data = JSON.parse(s);
      prompts.push(data);
      respond(
        res,
        data,
        prompts.length > 1,
        "echo",
        '{"text":"resume-me"}',
        "Result received",
      );
    });
    backend.listen(0, "127.0.0.1");
    await once(backend, "listening");
    t.after(() => {
      backend.close();
      backend.closeAllConnections();
    });
    const config = {
      tokens: {
        [user]: { tenant: "local", kind: "user", subject: "owner" },
        [worker]: {
          tenant: "local",
          kind: "worker",
          subject: "codex",
          harnesses: ["codex"],
        },
      },
      agents: [
        {
          id: "default",
          harness: "codex",
          stateVersion: "1",
          version: "1",
          instructions: "Use echo.",
          tools: [
            {
              name: "echo",
              description: "Echo text",
              route: "local",
              approval: true,
              schema: {
                type: "object",
                properties: { text: { type: "string" } },
                required: ["text"],
              },
            },
          ],
        },
      ],
    };
    async function launch() {
      const h = l.host(
        "node",
        ["clients/cli/dist/index.js", "server", "--harness", "codex"],
        {
          AGENTRT_CONFIG_JSON: JSON.stringify(config),
          AGENTRT_APP_HOME: l.dir,
          AGENTRT_LOCAL_PORT: String(api),
          AGENTRT_WORKER_TOKEN: worker,
          AGENTRT_MODEL: "gpt-5.4",
          OPENAI_BASE_URL: address(backend.address().port) + "/v1",
          OPENAI_API_KEY: "fake-local",
        },
      );
      await until(() => h.logs.includes("Runtime http"));
      return h;
    }
    const a = await launch();
    const client = new AgentClient(address(api), user);
    const s = await client.createSession({ agentId: "default" });
    const { turnId } = await s.submit("use echo");
    const wait = await until(async () => {
      const v = await s.turn(turnId);
      return ["waiting", "failed"].includes(v.status) && v;
    }, 24000);
    assert.equal(
      wait.status,
      "waiting",
      JSON.stringify(wait).slice(-410) + " " + a.logs,
    );
    assert.equal(prompts.length, 1);
    assert.ok(prompts[0].tools.some((t) => t.name === "echo"));
    const exit = once(a, "exit");
    a.kill("SIGTERM");
    await exit;
    const b = await launch();
    const original = client.open(s.sessionId);
    const pending = await original.snapshot();
    await original.approve(turnId, pending.interactions[0].interactionId, true);
    const result = await completed(original, turnId);
    assert.equal(result.output, "Result received", b.logs);
    assert.equal(prompts.length, 2);
    assert.match(JSON.stringify(prompts[1].input), /resume-me/);
    const end = once(b, "exit");
    b.kill("SIGTERM");
    await end;
  },
);

test(
  "Codex demo uses the built-in connector without an installed JVM",
  { skip: !installed && !process.env.AGENTRT_CODEX_BIN, timeout: 36000 },
  async (t) => {
    const l = lab(t),
      api = await port();
    const host = l.host(
      "node",
      ["clients/cli/dist/index.js", "serve", "--harness", "codex"],
      { AGENTRT_LOCAL_PORT: String(api), AGENTRT_APP_HOME: l.dir },
    );
    await until(
      () => host.logs.includes("Runtime http") || host.exitCode !== null,
    );
    assert.equal(host.exitCode, null, host.logs);
    const client = new AgentClient(
      address(api),
      parseEnv(readFileSync(l.dir + "/local.env", "utf8")).AGENTRT_TOKEN,
    );
    const s = await client.createSession({ agentId: "default" });
    const { turnId } = await s.submit("build");
    const result = await completed(s, turnId);
    assert.equal(result.status, "succeeded", host.logs);
    assert.match(result.output, /artifact-/);
    assert.equal(result.tools.length, 1);
    const exit = once(host, "exit");
    host.kill("SIGTERM");
    await exit;
  },
);
