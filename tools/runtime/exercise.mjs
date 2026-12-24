// Recovery drill. Does not connect to a running deployment or load user credentials.
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { once } from "node:events";
import {
  mkdtempSync,
  mkdirSync,
  rmSync,
  writeFileSync,
  existsSync,
} from "node:fs";
import { resolve, dirname } from "node:path";
import { fileURLToPath } from "node:url";
import { createServer } from "node:net";
import { setTimeout as sleep } from "node:timers/promises";
import { AgentClient } from "../../sdk/agent/runtime-ts/dist/index.js";
import { fixture } from "../../tests/runtime/e2e/fixture.mjs";

process.chdir(resolve(dirname(fileURLToPath(import.meta.url)), ".."));
const dist = existsSync("bin/runtime.mjs");
mkdirSync(".artifacts", { recursive: true });
const dir = mkdtempSync(resolve(".artifacts/recovery-"));
const probes = createServer().listen(0, "127.0.0.1");
await once(probes, "listening");
const port = probes.address().port;
await new Promise((resolve) => probes.close(resolve));
const service = await fixture();
const url = "http://127.0.0.1:" + port;
const user = crypto.randomUUID(),
  worker = crypto.randomUUID();
const cfg = {
  tokens: {
    [user]: { subject: "user", kind: "user", tenant: "demo" },
    [worker]: {
      subject: "worker",
      kind: "worker",
      tenant: "demo",
      harnesses: ["spring-ai"],
    },
  },
  agents: [
    {
      id: "default",
      version: "1",
      harness: "spring-ai",
      stateVersion: "1",
      instructions: "Use the build tool.",
      tools: [
        {
          name: "build",
          description: "Build",
          route: "connector",
          target: "lab",
          schema: { type: "object" },
          idempotent: true,
        },
      ],
    },
  ],
  connectors: [{ tenant: "demo", target: "lab", url: service.url + "/jobs" }],
};
writeFileSync(dir + "/config.json", JSON.stringify(cfg), { mode: 0o600 });
const owned = new Set();
function launch(name, args, env) {
  const p = spawn(name, args, {
    env: {
      PATH: process.env.PATH,
      HOME: dir,
      JAVA_HOME: process.env.JAVA_HOME,
      ...env,
    },
    stdio: ["ignore", "ignore", "inherit"],
  });
  owned.add(p);
  p.on("exit", () => owned.delete(p));
  return p;
}
async function kill(p) {
  if (!owned.has(p)) return;
  const done = once(p, "exit");
  p.kill("SIGKILL");
  await done;
}
async function until(condition) {
  const end = Date.now() + 30000;
  do {
    if (await condition()) return;
    await sleep(60);
  } while (Date.now() < end);
  throw Error("Recovery drill timed out");
}
const jvm = () =>
  launch(
    "java",
    [
      "-jar",
      (dist ? "lib/" : "workers/agent/spring-ai/target/") +
        "spring-ai-worker-0.1.0.jar",
    ],
    {
      AGENTRT_TOKEN: worker,
      AGENTRT_URL: url,
      OPENAI_BASE_URL: service.url + "/v1",
      OPENAI_API_KEY: "test",
    },
  );
try {
  launch(
    process.execPath,
    [dist ? "bin/runtime.mjs" : "runtime/server/dist/index.js"],
    {
      DATABASE_URL: dir + "/state.db",
      AGENTRT_CONFIG: dir + "/config.json",
      PORT: String(port),
    },
  );
  await until(() =>
    fetch(url + "/readyz")
      .then((r) => r.ok)
      .catch(() => false),
  );
  service.options.hold = true;
  service.options.dropReceipt = true;
  const api = new AgentClient(url, user);
  const thread = await api.createSession();
  const old = jvm();
  const submit = () => thread.submit("build", { requestId: "stable" });
  const { turnId } = await submit();
  await until(() => service.jobs.size === 1);
  await kill(old);
  service.options.hold = false;
  await until(
    async () => (await thread.turn(turnId)).tools[0].status === "succeeded",
  );
  assert.equal((await submit()).turnId, turnId);
  const fresh = jvm();
  await until(async () => (await thread.turn(turnId)).status === "succeeded");
  assert.notEqual(old.pid, fresh.pid);
  const graph = await thread.graph(turnId);
  assert.equal(graph.steps.filter((s) => s.kind === "apply").length, 1);
  assert.equal(service.jobs.size, 1);
  assert.deepEqual([...service.attempts.values()], [1]);
  assert.equal(service.prompts.length, 2);
  const tools = service.prompts[1].messages.filter((m) => m.role === "tool");
  assert.equal(tools.length, 1);
  assert.equal(
    tools[0].tool_call_id,
    (await thread.turn(turnId)).tools[0].callId,
  );
  console.log(
    JSON.stringify({
      turnId,
      workers: [old.pid, fresh.pid],
      models: 2,
      externalJobs: 1,
      applied: 1,
      status: "succeeded",
    }),
  );
} finally {
  await Promise.all([...owned].map(kill));
  service.server.closeAllConnections();
  service.server.close();
  rmSync(dir, { force: true, recursive: true });
}
