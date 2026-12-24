import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { execFileSync, spawnSync } from "node:child_process";
import { parseEnv } from "node:util";
import { once } from "node:events";
import { lab, port, until, address, completed } from "../e2e/lab.mjs";
import { fixture } from "../e2e/fixture.mjs";
import { AgentClient } from "../../../sdk/agent/runtime-ts/dist/index.js";
import { startApp } from "../../../app-server/dist/app.js";

const cli = "clients/cli/dist/index.js";
const creds = (dir) => parseEnv(readFileSync(dir + "/local.env", "utf8"));
const childPid = (parent) =>
  Number(
    execFileSync("ps", ["-A", "-o", "pid=,ppid="], { encoding: "utf8" })
      .split("\n")
      .map((line) => line.trim().split(/\s+/))
      .find(([, ppid]) => Number(ppid) === parent)?.[0],
  );
const children = (pid) =>
  execFileSync("ps", ["-A", "-o", "ppid="], { encoding: "utf8" })
    .split("\n")
    .filter((line) => Number(line) === pid).length;
async function ready(host) {
  await until(
    () => host.logs.includes("Runtime http") || host.exitCode !== null,
  );
  assert.equal(host.exitCode, null, host.logs);
}
async function stop(host) {
  const exit = once(host, "exit");
  host.kill("SIGTERM");
  assert.equal((await exit)[0], 0, host.logs);
}
for (const mode of ["embedded", "subprocess", "remote"]) {
  test(
    "native single-command demo / " + mode,
    { timeout: 30000 },
    async (t) => {
      const l = lab(t),
        api = await port(),
        model = await port();
      const env = {
        AGENTRT_LOCAL_PORT: String(api),
        AGENTRT_APP_HOME: l.dir,
        AGENTRT_FIXTURE_PORT: String(model),
        AGENTRT_LEASE_MS: "1200",
      };
      const host = l.host("node", [cli, "serve", "--mode", mode], env);
      await ready(host);
      const tokens = creds(l.dir);
      if (mode === "subprocess") {
        const first = await until(() => childPid(host.pid));
        process.kill(first, "SIGKILL");
        await until(() => {
          const next = childPid(host.pid);
          return next && next !== first;
        });
      }
      const client = new AgentClient(address(api), tokens.AGENTRT_TOKEN);
      const s = await client.createSession({ agentId: "default" });
      const { turnId } = await s.submit("complete this job");
      if (mode === "remote") {
        assert.equal((await s.turn(turnId)).status, "queued");
        l.host("node", ["workers/agent/dist/index.js"], {
          AGENTRT_URL: address(api),
          AGENTRT_TOKEN: tokens.AGENTRT_WORKER_TOKEN,
          AGENTRT_MODEL: "fixture",
          OPENAI_BASE_URL: address(model) + "/v1",
        });
      }
      const result = await completed(s, turnId);
      assert.equal(result.status, "succeeded", host.logs);
      assert.match(result.output, /artifact-/);
      assert.equal(children(host.pid), mode === "subprocess" ? 1 : 0);
      await stop(host);
    },
  );
}

for (const harness of ["typescript", "pi", "codex"]) {
  test(
    harness + " / same Turn after server crash with parallel jobs",
    {
      timeout: 38000,
      skip:
        harness === "codex" &&
        !process.env.AGENTRT_CODEX_BIN &&
        spawnSync("codex", ["--version"]).status !== 0,
    },
    async (t) => {
      const l = lab(t),
        api = await port(),
        model = await fixture(),
        token = crypto.randomUUID(),
        worker = crypto.randomUUID();
      t.after(() => {
        model.server.close();
        model.server.closeAllConnections();
      });
      Object.assign(model.options, {
        calls: ["build", "build"],
        hold: true,
        dropReceipt: true,
      });
      const config = {
        tokens: {
          [token]: { tenant: "local", subject: "user", kind: "user" },
          [worker]: {
            tenant: "local",
            subject: "worker",
            kind: "worker",
            harnesses: [harness],
          },
        },
        agents: [
          {
            id: "default",
            version: "1",
            harness,
            stateVersion: "1",
            instructions: "Use tools.",
            tools: [
              {
                name: "build",
                description: "Build",
                route: "connector",
                target: "ci",
                schema: {
                  type: "object",
                  properties: { project: { type: "string" } },
                },
                idempotent: true,
              },
            ],
          },
        ],
        connectors: [
          { tenant: "local", target: "ci", url: model.url + "/jobs" },
        ],
      };
      const launch = () =>
        l.host("node", [cli, "server", "--harness", harness], {
          AGENTRT_APP_HOME: l.dir,
          AGENTRT_LOCAL_PORT: String(api),
          AGENTRT_WORKER_TOKEN: worker,
          AGENTRT_CONFIG_JSON: JSON.stringify(config),
          AGENTRT_MODEL: "fixture",
          AGENTRT_LEASE_MS: "1200",
          OPENAI_BASE_URL: model.url + "/v1",
          OPENAI_API_KEY: "fixture",
        });
      const a = launch();
      await ready(a);
      const client = new AgentClient(address(api), token);
      const s = await client.createSession({ agentId: "default" });
      const { turnId } = await s.submit("two jobs", { requestId: "req-1" });
      await until(
        async () =>
          model.jobs.size === 2 || (await s.turn(turnId)).status === "failed",
      );
      assert.equal(
        model.jobs.size,
        2,
        a.logs + " " + JSON.stringify(await s.turn(turnId)),
      );
      const checkpoint = (id = turnId) => {
        const db = new DatabaseSync(l.dir + "/runtime.db", { readOnly: true });
        try {
          return JSON.parse(
            db.prepare("SELECT payload FROM agentrt_turns WHERE turn_id=?").get(id)
              .payload,
          ).checkpoint;
        } finally {
          db.close();
        }
      };
      const before = checkpoint();
      if (harness === "codex") {
        assert.ok(before.codex.id);
        assert.equal(children(a.pid), 1);
      } else assert.equal(children(a.pid), 0);
      // Finish the second job out of order, crash with just one outstanding.
      const second = [...model.jobs.values()][1];
      second.status = "succeeded";
      second.result = { artifact: "artifact-" + second.handle };
      await until(
        async () =>
          (await s.turn(turnId)).tools.filter((t) => t.status === "succeeded")
            .length === 1,
      );

      await l.stop(a);
      model.options.hold = false;
      const b = launch();
      await ready(b);
      const reopened = client.open(s.sessionId);
      assert.equal(
        (await reopened.submit("two jobs", { requestId: "req-1" })).turnId,
        turnId,
      );
      const result = await completed(reopened, turnId);
      assert.equal(result.status, "succeeded", b.logs);
      assert.match(result.output, /artifact-/);
      assert.deepEqual([...model.attempts.values()], [1, 1]);
      assert.equal(model.prompts.length, 2);
      if (harness === "codex") {
        assert.equal(checkpoint().codex.id, before.codex.id);
        const inputs = model.prompts[1].input;
        const outputs = inputs.filter((i) => i.type === "function_call_output");
        assert.deepEqual(
          outputs.map((i) => i.call_id),
          ["call_0", "call_1"],
        );
        assert.ok(
          outputs.every((o) => JSON.stringify(o.output).includes("artifact-")),
        );
        assert.doesNotMatch(JSON.stringify(inputs), /agentrt-pending-/);
        assert.equal(
          inputs.filter((i) => JSON.stringify(i).includes("two jobs")).length,
          1,
        );
        const next = await reopened.submit("follow up");
        assert.equal(
          (await completed(reopened, next.turnId)).status,
          "succeeded",
        );
        assert.equal(checkpoint().codex.id, checkpoint(next.turnId).codex.id);
        assert.equal(model.prompts.length, 3);
        assert.match(JSON.stringify(model.prompts[2].input), /follow up/);
        await stop(b);
        return;
      }
      assert.ok(
        model.prompts[0].tools.some((t) => t.function.name === "build"),
      );
      assert.deepEqual(
        model.prompts[1].messages
          .filter((m) => m.role === "tool")
          .map((m) => m.tool_call_id),
        ["call-1-0", "call-1-1"],
      );
      await stop(b);
    },
  );
}
test("invalid local runtime binding fails closed", async () => {
  await assert.rejects(
    startApp(
      { tokens: {}, agents: [] },
      [{ harness: "spring-ai", mode: "embedded" }],
      {},
    ),
    /Unsupported/,
  );
});

test("embedded workers cannot claim with a user credential", async (t) => {
  const l = lab(t),
    user = crypto.randomUUID();
  await assert.rejects(
    startApp(
      {
        tokens: { [user]: { kind: "user", subject: "alice", tenant: "local" } },
        agents: [],
      },
      [{ harness: "typescript", mode: "embedded" }],
      {
        AGENTRT_WORKER_TOKEN: user,
        DATABASE_URL: l.dir + "/runtime.db",
        PORT: "0",
      },
    ),
    /worker credentials required/,
  );
});
if (process.env.MANAGED_AGENTSCOPE_WORKER === "true")
  for (const harness of ["spring-ai", "agentscope"]) {
    test(
      harness + " runs as a supervised JVM",
      { timeout: 50000 },
      async (t) => {
        const l = lab(t),
          api = await port();
        const host = l.host("node", [cli, "serve", "--harness", harness], {
          AGENTRT_APP_HOME: l.dir,
          AGENTRT_LOCAL_PORT: String(api),
        });
        await ready(host);
        const client = new AgentClient(address(api), creds(l.dir).AGENTRT_TOKEN);
        const s = await client.createSession({ agentId: "default" });
        const { turnId } = await s.submit("build");
        const result = await completed(s, turnId, 35000);
        assert.equal(result.status, "succeeded", host.logs);
        assert.match(result.output, /artifact-/);
        await stop(host);
      },
    );
  }
