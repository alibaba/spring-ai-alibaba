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
    const release = process.env.SAA_ARCHIVE;
    assert.ok(release);
    const cwd = ctx.dir;
    execFileSync("tar", ["xzf", resolve(release), "-C", cwd]);
    assert.ok(!existsSync(cwd + "/.saa"));
    const api = await port(),
      fixture = await port();
    const env = {
      SAA_HOME: cwd + "/.saa/client",
      SAA_LOCAL_PORT: String(api),
      SAA_FIXTURE_PORT: String(fixture),
          SAA_MODE: "local",
      SAA_URL: address(api),
      DATABASE_URL: cwd + "/.saa/runtime.db",
      OPENAI_BASE_URL: address(fixture) + "/v1",
    };
    async function launch() {
      const server = ctx.host("node", ["bin/saa.mjs", "serve"], env, cwd);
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
      const token = readFileSync(cwd + "/.saa/local.env", "utf8").match(
        /^SAA_TOKEN=(.+)$/m,
      )[1];
      const run = async (command, args, config = {}) => {
        const commandProcess = ctx.host(
          command,
          args,
          { ...env, SAA_TOKEN: token, ...config },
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
        { SAA_SESSION: sessionId },
      );
      assert.match(java, /artifact-/);
      const cli = (...args) =>
        run("node", ["bin/saa.mjs", "--json", "--session", sessionId, ...args]);
      await shutdown(server);
      server = await launch();
      const read = JSON.parse(await cli("turn", turnId));
      assert.equal(read.status, "succeeded");
      const res = await fetch(address(api) + "/v1/session/list", {
        method: "POST",
        headers: { authorization: "Bearer " + token },
        body: JSON.stringify({ version: "saa.v1", data: {} }),
      });
      assert.equal(res.status, 200);
      assert.equal((await res.json()).data.items.length, 1);
    } finally {
      if (server.exitCode === null) await shutdown(server);
    }
  },
);
