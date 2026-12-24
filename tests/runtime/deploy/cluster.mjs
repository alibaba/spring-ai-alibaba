import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { AgentClient } from "../../../sdk/agent/runtime-ts/dist/index.js";
import { completed, until } from "../e2e/lab.mjs";
const kube = (...args) => execFileSync("kubectl", args, { encoding: "utf8" });
const name = process.env.KIND_TEST_NAME;
assert.match(name, /^agentrt-[a-f0-9]{8}$/);
assert.equal(kube("config", "current-context").trim(), "kind-" + name);
const multi = process.env.AGENTRT_KIND_MULTINODE === "true";
const fixture = (path, options) =>
  JSON.parse(
    kube(
      "exec",
      "fixture",
      "--",
      "node",
      "-e",
      "fetch(" +
        JSON.stringify("http://127.0.0.1:9401/" + path) +
        "," +
        JSON.stringify(options) +
        ").then(r=>r.text()).then(console.log)",
    ),
  );
const configure = (options) =>
  fixture("config", { method: "POST", body: JSON.stringify(options) });
const pod = () =>
  JSON.parse(
    kube("get", "pods", "-l", "app=test-worker", "-o", "json"),
  ).items.find((p) => !p.metadata.deletionTimestamp);
const session = await new AgentClient(
  process.env.AGENTRT_URL,
  process.env.AGENTRT_TOKEN,
).createSession({ agentId: "review" });
const { turnId } = await session.submit("Build");
const pending = await until(
  async () => (await session.snapshot()).interactions[0],
  45000,
);
const original = pod();
let start = Date.now();
if (multi) {
  const node = name + "-worker";
  assert.equal(original.spec.nodeName, node);
  const label = execFileSync(
    "docker",
    [
      "inspect",
      "--format",
      '{{index .Config.Labels "io.x-k8s.kind.cluster"}}',
      node,
    ],
    { encoding: "utf8" },
  ).trim();
  assert.equal(label, name);
  configure({ hold: true, dropReceipt: true });
  await session.approve(turnId, pending.interactionId, true);
  await until(() => fixture("stats").jobs[0]?.status === "running", 16000);
  kube("uncordon", name + "-control-plane");
  start = Date.now();
  execFileSync("docker", ["kill", node]);
  kube("delete", "node", node, "--wait=false");
  configure({ hold: false });
} else {
  kube("scale", "deploy/test-worker", "--replicas=0");
  kube(
    "wait",
    "--for=delete",
    "pods",
    "-l",
    "app=test-worker",
    "--timeout=65s",
  );
  await session.approve(turnId, pending.interactionId, true);
  await until(
    async () => (await session.turn(turnId)).tools[0]?.status === "succeeded",
    25000,
  );
  kube("scale", "deploy/test-worker", "--replicas=1");
}
const turn = await completed(session, turnId, 100000);
const next = pod();
assert.notEqual(original.metadata.uid, next.metadata.uid);
if (multi) assert.equal(next.spec.nodeName, name + "-control-plane");
assert.equal(turn.status, "succeeded");
const stats = fixture("stats");
assert.equal(stats.jobs.length, 1);
assert.equal(stats.jobs[0].executionId, turn.tools[0].executionId);
assert.equal(stats.prompts.length, 2);
assert.deepEqual(Object.values(stats.attempts), [1]);
const elapsedMs = Date.now() - start;
assert.ok(elapsedMs < 120000);
console.log({
  turnId,
  from: original.spec.nodeName,
  to: next.spec.nodeName,
  elapsedMs,
  modelRequests: stats.prompts.length,
  toolSubmissions: 1,
});
