import { test } from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { readFileSync, existsSync } from "node:fs";
import { resolve } from "node:path";
import { once } from "node:events";
import { lab, port, until, address } from "../e2e/lab.mjs";

test(
  "Fresh distribution, desktop service, JS/Java SDK and offline CLI resume",
  { timeout: 65000 },
  async (t) => {
    const ctx = lab(t);
    const release = process.env.AGENTRT_ARCHIVE;
    assert.ok(release);
    const cwd = ctx.dir;
    execFileSync("tar", ["xzf", resolve(release), "-C", cwd]);
    assert.ok(!existsSync(cwd + "/.agentrt"));
    const api = await port(),
      fixture = await port();
    const env = {
      AGENTRT_HOME: cwd + "/.agentrt/client",
      AGENTRT_LOCAL_PORT: String(api),
      AGENTRT_FIXTURE_PORT: String(fixture),
          AGENTRT_MODE: "local",
      AGENTRT_URL: address(api),
      DATABASE_URL: cwd + "/.agentrt/runtime.db",
      OPENAI_BASE_URL: address(fixture) + "/v1",
    };
    async function launch() {
      const server = ctx.host("node", ["bin/agentrt", "serve"], env, cwd);
      await until(
        () =>
          server.logs.includes("Runtime http://") || server.exitCode !== null,
      );
      assert.equal(server.exitCode, null, server.logs);
      return server;
    }
    async function shutdown(server) {
      const exited = once(server, "exit");
      server.kill("SIGTERM");
      await exited;
    }
    let server = await launch();
    try {
      const token = readFileSync(cwd + "/.agentrt/local.env", "utf8").match(
        /^AGENTRT_TOKEN=(.+)$/m,
      )[1];
      const run = async (command, args, config = {}) => {
        const commandProcess = ctx.host(
          command,
          args,
          { ...env, AGENTRT_TOKEN: token, ...config },
          cwd,
        );
        const [code] = await once(commandProcess, "exit");
        assert.equal(code, 0, commandProcess.logs);
        return commandProcess.logs;
      };
      const proof = await run("node", ["bin/exercise.mjs"]);
      assert.match(proof, /"externalJobs":1/);
      const example = await run("node", ["examples/client.mjs"]);
      assert.match(example, /succeeded/);
      const { sessionId, turnId } = JSON.parse(example.split("\n")[0]);
      const java = await run(
        "java",
        ["-cp", "lib/spring-ai-worker-0.1.0.jar", "examples/Chat.java"],
        { AGENTRT_SESSION: sessionId },
      );
      assert.match(java, /artifact-/);
      const cli = (...args) =>
        run("node", ["bin/agentrt", "--json", "--session", sessionId, ...args]);
      await shutdown(server);
      server = await launch();
      const read = JSON.parse(await cli("turn", turnId));
      assert.equal(read.status, "succeeded");
      const res = await fetch(address(api) + "/v1/session/list", {
        method: "POST",
        headers: { authorization: "Bearer " + token },
        body: JSON.stringify({ version: "agentrt.v1", data: {} }),
      });
      assert.equal(res.status, 200);
      assert.equal((await res.json()).data.items.length, 1);
    } finally {
      if (server.exitCode === null) await shutdown(server);
    }
  },
);
