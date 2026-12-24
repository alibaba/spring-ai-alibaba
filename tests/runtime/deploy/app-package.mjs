import test from "node:test";
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { once } from "node:events";
import { resolve } from "node:path";
import { readFileSync } from "node:fs";
import { parseEnv } from "node:util";
import { lab, port, until, address } from "../e2e/lab.mjs";
import { AgentClient } from "../../../sdk/agent/runtime-ts/dist/index.js";

test(
  "unpacked app runs Pi and TypeScript without Java or package installation",
  { timeout: 60000 },
  async (t) => {
    const l = lab(t),
      api = await port();
    execFileSync("tar", [
      "xzf",
      resolve(process.env.AGENTRT_APP_ARCHIVE),
      "-C",
      l.dir,
    ]);
    const host = l.host(
      process.execPath,
      ["bin/agentrt", "server", "--demo"],
      {
        AGENTRT_LOCAL_PORT: String(api),
        PATH: l.dir,
        AGENTRT_WORKERS: JSON.stringify(
          ["pi", "typescript"].map((harness) => ({
            harness,
            mode: "embedded",
          })),
        ),
      },
      l.dir,
    );
    await until(
      () => host.logs.includes("Runtime http") || host.exitCode !== null,
    );
    assert.equal(host.exitCode, null, host.logs);
    assert.equal((await fetch(address(api) + "/chat.js")).status, 200);
    const { AGENTRT_TOKEN } = parseEnv(
      readFileSync(l.dir + "/.agentrt/local.env", "utf8"),
    );
    const client = new AgentClient(address(api), AGENTRT_TOKEN);
    await Promise.all(
      ["pi", "typescript"].map(async (agentId) => {
        const session = await client.createSession({ agentId });
        const { turnId } = await session.submit("build this");
        const terminal = await until(async () => {
          const v = await session.turn(turnId);
          return ["succeeded", "failed"].includes(v.status) && v;
        }, 26000);
        assert.equal(terminal.status, "succeeded", host.logs);
        assert.match(terminal.output, /artifact-/);
      }),
    );
    const exit = once(host, "exit");
    host.kill("SIGTERM");
    assert.equal((await exit)[0], 0);
  },
);
