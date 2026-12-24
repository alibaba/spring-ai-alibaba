// Docker Desktop local profile only. Never replace a service in the user's running Compose project.
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { createInterface } from "node:readline";
import { once } from "node:events";
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { parseEnv } from "node:util";
import {
  ManagedAgentClient as Client,
  ManagedChannel,
} from "../../sdk/agent/typescript/dist/index.js";

import { checkClients } from "./dual-mode.mjs";
import { modelRoute } from "../../tools/runtime/model-routes.mjs";
import { checkPi } from "../../cloud-agents/scripts/check-pi.mjs";
process.chdir(resolve(import.meta.dirname, "../.."));
const deploy = resolve("cloud-agents/deploy");
const file = join(deploy, "local/.env");
const local = parseEnv(readFileSync(file, "utf8"));
assert.equal(local.MANAGED_DURABLE_MQ_ENDPOINT, "mq:19981");
const target = resolve("cloud-agents/agent-service/target");
const jars = readdirSync(target).filter((name) => name.endsWith("-exec.jar"));
assert.equal(jars.length, 1, "Package the Agent Service first");
const gatewayTarget = resolve("cloud-agents/gateway/target");
const gatewayJars = readdirSync(gatewayTarget).filter((x) =>
  x.endsWith("-exec.jar"),
);
assert.equal(gatewayJars.length, 1, "Package the Gateway first");
const workerTarget = resolve("cloud-agents/tool-worker/target");
const handsJars = readdirSync(workerTarget).filter((x) =>
  x.endsWith("-exec.jar"),
);
assert.equal(handsJars.length, 1, "Package the Tool Worker first");
const live = process.env.AGENTRT_TEST_QWEN === "1";
if (live && !process.env.DASHSCOPE_API_KEY)
  throw Error("Live Pi check requires DASHSCOPE_API_KEY");
const project = "agentrt-bridge-" + crypto.randomUUID().slice(0, 8);
const dir = mkdtempSync(join(tmpdir(), project));
const overlay = join(dir, "test.json");
const javaOpts =
  "-XX:ActiveProcessorCount=2 -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k";
writeFileSync(
  overlay,
  JSON.stringify({
    services: {
      ...Object.fromEntries(
        ["gateway", "schema-durable"].map((name) => [
          name,
          {
            ...(name === "gateway" && {
              volumes: [join(gatewayTarget, gatewayJars[0]) + ":/app.jar:ro"],
            }),
            environment: {
              JAVA_TOOL_OPTIONS: javaOpts + " -Xmx160m",
            },
          },
        ]),
      ),
      ...(live ? {} : { runtime: { deploy: { replicas: 2 } } }),
      ...(process.env.AGENTRT_TEST_WEB === "true" && {
        "control-plane": {
          volumes: [resolve("cloud-agents/control-plane/ui") + ":/ui:ro"],
        },
      }),
      "agent-service": {
        environment: {
          JAVA_TOOL_OPTIONS: javaOpts + " -Xmx240m",
        },
        volumes: [join(target, jars[0]) + ":/app.jar:ro"],
      },
      "tool-worker": {
        environment: {
          JAVA_TOOL_OPTIONS: javaOpts + " -Xmx160m",
        },
        volumes: [join(workerTarget, handsJars[0]) + ":/app.jar:ro"],
      },
      model: { ports: ["127.0.0.1::8090"] },
      // Topic provisioning starts a JVM per resource before the proxy listens.
      mq: {
        environment: {
          JAVA_TOOL_OPTIONS:
            "-XX:+UseSerialGC -XX:TieredStopAtLevel=1 -Xss512k",
        },
        healthcheck: { retries: 60 },
      },
    },
  }),
);
const env = {
  PATH: process.env.PATH,
  HOME: process.env.HOME,
  AGENTRT_ADMIN_TOKEN: crypto.randomUUID(),
  AGENTRT_PREVIEW_KEY: crypto.randomUUID(),
  BIND_ADDRESS: "127.0.0.1",
  CONTROL_PLANE_PUBLIC_PORT: "0",
  ...Object.fromEntries(
    [
      "AGENTRT_RUNTIME_IMAGE",
      "AGENTRT_AGENT_IMAGE",
      "IMAGE_REPOSITORY",
      "SERVICE_VERSION",
    ]
      .filter((k) => process.env[k])
      .map((k) => [k, process.env[k]]),
  ),
};
// Keep live credentials out of files, command arguments and the fixture service.
if (live) {
  const model = {
    provider: "openai",
    api: "openai-completions",
    id: "qwen4-max",
    baseUrl: "https://dashscope.aliyuncs.com/compatible-mode/v1",
    credentialEnv: "MANAGED_MODEL_API_KEY",
  };
  env.AGENTRT_MODEL_ROUTE = modelRoute(model);
  env.OPENAI_BASE_URL = model.baseUrl;
  env.AGENTRT_MODEL = model.id;
  env.MANAGED_MODEL_API_KEY = process.env.DASHSCOPE_API_KEY;
  env.MANAGED_DURABLE_MODEL_BINDINGS = JSON.stringify({
    default: model,
    live: model,
  });
}
const dc = (...args) =>
  execFileSync(
    "docker",
    [
      "compose",
      "-p",
      project,
      "--env-file",
      file,
      "--env-file",
      process.env.AGENTRT_TEST_RUNTIME_ENV ??
        join(deploy, "local/.env.runtime"),
      "-f",
      join(deploy, "compose.yaml"),
      "-f",
      join(deploy, "local/compose.yaml"),
      "-f",
      join(deploy, "runtime.yaml"),
      "-f",
      overlay,
      ...args,
    ],
    {
      encoding: "utf8",
      env,
      stdio: ["ignore", "pipe", "inherit"],
      timeout: 350000,
    },
  ).trim();
const endpoint = (name, port) => {
  const address = dc("port", name, port);
  assert.match(address, /^127\.0\.0\.1:\d+$/);
  return "http://" + address;
};
try {
  // Avoid competing with the application JVMs while mqadmin provisions each topic.
  dc("up", "-d", "--wait", "--wait-timeout", "320", "mq");
  dc("up", "-d", "--wait", "--wait-timeout", "320");
  const replicas = dc("ps", "--status", "running", "-q", "agent-worker").split(
    "\n",
  );
  assert.equal(
    replicas.length,
    2,
    "Cloud Agents needs two managed Pi replicas for failover",
  );
  const url = endpoint("gateway", "18080");
  const login = async (u, p) =>
    Client.connect(url, (await Client.login(url, u, p)).token);
  const admin = await login(
    local.CONTROL_PLANE_BOOTSTRAP_ADMIN,
    local.CONTROL_PLANE_BOOTSTRAP_PASSWORD,
  );
  const username = "dr-" + crypto.randomUUID().slice(0, 8),
    initialPassword = crypto.randomUUID();
  await admin.call("/api/admin/users", { username, initialPassword });
  const client = await login(username, initialPassword);
  if (live) {
    const { agent, definition } = await client.ensurePersonalAgent({
      model: "live",
    });
    const workspace = client.workspace(definition.workspaceId);
    const marker = "pi-health-" + crypto.randomUUID();
    await workspace.putSkill(
      "review",
      "---\nname: review\ndescription: test the managed engine\n---\n" + marker,
    );
    const revision = await workspace.publish();
    await client.adoptWorkspace(
      agent.id,
      definition.workspaceId,
      revision.version,
      definition.version,
    );
    await checkPi(client, agent.id, marker);
  } else {
    await verifyGateway({
      client,
      url,
      admin,
      login,
      replicas,
      username,
      initialPassword,
    });
    if (process.env.AGENTRT_TEST_SUITE === "1") {
      for (const test of ["test-clients", "test-outage"]) {
        execFileSync("tools/managed-native.sh", [test], {
          env: {
            ...env,
            JAVA_HOME: process.env.JAVA_HOME,
            COMPOSE_PROJECT_NAME: project,
          },
          stdio: "inherit",
        });
      }
    }
  }
} catch (error) {
  console.error("Gateway scenario failed", error.name, error.status ?? "");
  console.error(dc("ps", "--all", "--format", "{{.Name}} {{.Status}}"));
  throw error;
} finally {
  dc("down", "-v", "-t", "3", "--remove-orphans");
  rmSync(dir, { recursive: true, force: true });
}

async function verifyGateway({
  client,
  url,
  admin,
  login,
  replicas,
  username,
  initialPassword,
}) {
  const { agent, definition } = await client.ensurePersonalAgent({
    model: "fixture",
  });
  assert.equal(definition.harness, "pi");
  assert.equal(definition.harnessVersion, "1.10.0");
  await assert.rejects(
    client.createAgent({ name: "forbidden-" + project, harness: "codex" }),
    (e) => e.status === 400 && /managed Pi/.test(e.message),
  );
  await assert.rejects(
    client.call(
      "/api/v1/agents/" + agent.id + "/definition",
      {
        name: agent.displayName,
        version: definition.version,
        harnessVersion: "latest",
      },
      undefined,
      undefined,
      "PATCH",
    ),
    (e) => e.status === 400 && /managed Pi/.test(e.message),
  );
  assert.equal((await client.definition(agent.id)).version, definition.version);
  const create = () => client.createSession({ agentId: agent.id });
  const old = await create();
  const sandbox = await client.call("/api/environments", {
    name: "workspace-" + project,
    type: "local",
  });
  const isolated = await client.createAgent({
    name: "Sandbox " + project,
    model: "fixture",
    defaultEnvironmentId: sandbox.id,
    system: "Report the actual tool result.",
    maxIters: 6,
    tools: [
      {
        type: "agent_toolset",
        defaultConfig: { enabled: true },
        configs: [
          ...["execute", "read_file", "write_file"].map((name) => ({
            name,
            enabled: true,
            permissionPolicy: { type: "always_ask" },
          })),
        ],
      },
    ],
  });
  assert.equal((await old.view()).executionEngine, "agentrt.v1");
  assert.ok((await old.view()).executionResources.modelRoute);
  const workspace = client.workspace(definition.workspaceId);
  await workspace.setMcp(
    { name: "probe", url: "http://model:8090/mcp", transport: "http" },
    "always_allow",
  );
  // The resource-probe fixture reads this file before invoking the MCP tool.
  await workspace.putSkill(
    "local-skill",
    "---\nname: local-skill\ndescription: local-skill-marker\n---\nRead only.",
  );
  const publish = async (marker) => {
    await workspace.putSkill(
      "review",
      "---\nname: review\ndescription: inspect changes\n---\n" + marker,
    );
    const revision = await workspace.publish();
    const current = await client.definition(agent.id);
    await client.adoptWorkspace(
      agent.id,
      definition.workspaceId,
      revision.version,
      current.version,
    );
    return create();
  };
  const isolatedSession = await client.createSession({
    agentId: isolated.agent.id,
  });
  assert.equal((await isolatedSession.view()).executionResources.harness, "pi");
  assert.equal((await old.view()).executionResources.harness, "pi");
  assert.equal((await old.view()).executionResources.harnessVersion, "1.10.0");
  assert.equal(
    (await isolatedSession.view()).executionResources.harnessVersion,
    "1.10.0",
  );
  assert.notEqual(
    (await old.view()).executionResources.definitionVersion,
    (await isolatedSession.view()).executionResources.definitionVersion,
  );
  const session = await publish("original-skill-17");
  const current = await publish("changed-skill-32");
  const resources = (await session.snapshot()).executionResources;
  const updated = (await current.snapshot()).executionResources;
  await checkPi(client, agent.id, "changed-skill-32", "frozen-skill");
  assert.match(resources.skills.review, /^[0-9a-f]{64}$/);
  assert.notEqual(resources.skills.review, updated.skills.review);
  assert.equal(resources.modelRoute, updated.modelRoute);
  assert.equal((await session.view()).executionEngine, "agentrt.v1");
  const waitFor = async (id, status, target = session) => {
    for (let i = 0; i < 60; i++) {
      const run = await target.run(id);
      assert.notEqual(run.status, "FAILED", JSON.stringify(run));
      if (run.status === status) return;
      await sleep(500);
    }
    assert.fail(
      "Timed out waiting for " +
        id +
        " to reach " +
        status +
        " " +
        JSON.stringify(await target.snapshot()).slice(-1800),
    );
  };
  // Exercise real directed delivery, including cancellation during inference
  // and during a remote tool attempt. Do not use the session's final state
  // alone as proof that the owner or the Hands actually received the signal.
  const inspect = (path, data) =>
    JSON.parse(
      dc(
        "exec",
        "-T",
        "runtime",
        "node",
        "--input-type=module",
        "-e",
        `
    const res=await fetch('http://localhost:8100'+process.argv[1],{headers:{Authorization:"Bearer "+process.env.AGENTRT_ADMIN_TOKEN,"Content-Type":"application/json"},
    method:process.argv[2]?"POST":"GET",body:process.argv[2]||undefined});
    if(!res.ok) throw Error(process.argv[1]+": "+res.status);
    const body=await res.json();console.log(JSON.stringify(body.data??body));
  `,
        path,
        data ? JSON.stringify({ version: "agentrt.v1", data }) : "",
      ),
    );
  const countLog = (service, marker) =>
    dc("logs", "--no-color", service).split(marker).length - 1;
  async function expectLog(service, marker, previous = 0) {
    for (let i = 0; i < 40; i++) {
      if (countLog(service, marker) > previous) return;
      await sleep(350);
    }
    assert.fail("Missing delivery on " + service + " for " + marker);
  }
  async function verifyOwners(old = new Set()) {
    // Each Pi has one slot. Keep both busy before canceling either one.

    const sessions = await Promise.all(
      replicas.map(async () => {
        const target = await client.createSession({
          agentId: isolated.agent.id,
        });
        const prompt = "outage-inference-" + crypto.randomUUID();
        const owner = await target.submit(prompt);
        try {
          await expectLog("model", "inference-start " + prompt);
        } catch (error) {
          const diagnostics = inspect("/v1/admin/diagnostics", {
            sessionId: target.sessionId,
            turnId: owner.turnId,
          });
          console.error(
            "Missing owner input",
            diagnostics.status,
            diagnostics.events.map((e) => [e.type, e.at, e.runId]),
          );
          throw error;
        }
        return { target, owner };
      }),
    );
    await Promise.all(
      sessions.map(async ({ target, owner }) => {
        await target.cancel(owner.turnId);
        await waitFor(owner.turnId, "CANCELLED", target);
      }),
    );
    // Compose interleaves historical logs across replicas. Inspect only
    // the current subscription of each container, including after restart.
    const received = await Promise.all(
      replicas.map(async (id) => {
        for (let i = 0; i < 40; i++) {
          const log = execFileSync("docker", ["logs", id], {
            env,
            encoding: "utf8",
            stdio: ["ignore", "pipe", "pipe"],
          });
          const latest = log
            .split("Agent subscribed to turn-ready and turn-owner ")
            .at(-1);
          const owner = latest.split(/\s/)[0];
          const match = latest.match(/Received turn-owner (\S+) (\S+)/);
          if (match && !old.has(owner)) {
            assert.equal(match[1], owner);
            return match;
          }
          await sleep(350);
        }
        assert.fail("No owner control for current Pi process in " + id);
      }),
    );
    assert.equal(new Set(received.map((m) => m[2])).size, replicas.length);
    const owners = new Set(received.map((m) => m[1]));
    assert.equal(owners.size, replicas.length);
    return owners;
  }
  const owners = await verifyOwners();
  dc("restart", "-t", "3", "agent-worker");
  const activeOwners = await verifyOwners(owners);
  console.log(
    "Both Pi owners received targeted controls before and after restart",
  );
  const cancelSession = await client.createSession({
    agentId: isolated.agent.id,
  });
  const original = globalThis.fetch;
  let parent;
  globalThis.fetch = async (...params) => {
    const response = await original(...params);
    if (String(params[0]).endsWith("/requests"))
      parent = response.headers.get("traceparent");
    return response;
  };
  const pendingTool = await cancelSession
    .submit("durable-probe")
    .finally(() => {
      globalThis.fetch = original;
    });
  assert.match(parent ?? "", /^00-[0-9a-f]{32}-[0-9a-f]{16}-01$/);
  await waitFor(pendingTool.turnId, "WAITING", cancelSession);
  const approval = (await cancelSession.snapshot()).interactions[0];
  const running = countLog("runtime", "Applied hands-updates running");
  await cancelSession.approve(pendingTool.turnId, approval.interactionId, true);
  await expectLog("runtime", "Applied hands-updates running", running);
  await cancelSession.cancel(pendingTool.turnId);
  await waitFor(pendingTool.turnId, "CANCELLED", cancelSession);
  await expectLog("runtime", "Published hands-controls");
  await expectLog("runtime", "Applied hands-updates canceled");
  await expectLog("runtime", "Committed Hands completion");
  console.log("Directed Agent and Hands cancellation over RocketMQ verified");
  const diag = inspect("/v1/admin/diagnostics", {
    sessionId: cancelSession.sessionId,
    turnId: pendingTool.turnId,
  });
  assert.equal(diag.traceId, parent.split("-")[1]);
  assert.equal(diag.status, "canceled");
  assert.ok(diag.tools.some((t) => t.status === "canceled"));
  assert.ok(!JSON.stringify(diag).includes("durable-probe"));
  const metrics = () => inspect("/metrics");
  // A hard restart may leave recently heartbeating instances online for up
  // to the registry TTL. Verify expiry and the identities of both replacements.
  let list = [];
  for (let i = 0; i <= 17; i++) {
    list = metrics().instances.filter((x) => x.online && x.role === "worker");
    if (list.length === 2 && list.every((x) => activeOwners.has(x.instanceId)))
      break;
    await sleep(1000);
  }
  assert.deepEqual(new Set(list.map((x) => x.instanceId)), activeOwners);
  assert.equal(list.length, 2);
  const { subject, instanceId } = list[0];
  const drain = (enabled) =>
    inspect("/v1/admin/drain", { subject, instanceId, enabled });
  drain(true);
  try {
    const instances = metrics().instances;
    assert.equal(instances.find((i) => i.instanceId === instanceId).free, 0);
    assert.ok(
      instances.find((i) => i.instanceId === list[1].instanceId).free > 0,
    );
    const task = await cancelSession.submit("local-probe");
    await waitFor(task.turnId, "SUCCEEDED", cancelSession);
    const continuation = inspect("/v1/admin/diagnostics", {
      sessionId: cancelSession.sessionId,
      turnId: task.turnId,
    });
    const claims = continuation.events.filter((e) => e.type === "turn.claimed");
    assert.ok(claims.length > 0);
    assert.ok(claims.every((e) => e.instanceId === list[1].instanceId));
  } finally {
    drain(false);
  }
  console.log(
    "Gateway Trace, redacted diagnosis, live metrics and per-instance drain verified",
  );
  if (process.env.AGENTRT_TEST_DRAIN === "1") {
    const { verifyDrain } = await import("./managed-drain.mjs");
    await verifyDrain({ client, agentId: isolated.agent.id, env, dc, waitFor });
  }
  if (process.env.AGENTRT_TEST_CAPACITY === "1") {
    const { managedBaseline } = await import("./managed-baseline.mjs");
    await managedBaseline({ client, agentId: isolated.agent.id, dc, waitFor });
  }
  if (process.env.AGENTRT_TEST_PLACEMENT === "true") {
    const { verifyPlacement } = await import("./placement.mjs");
    await verifyPlacement({
      dir,
      env,
      client,
      url,
      agentId: isolated.agent.id,
      modelEndpoint: endpoint("model", "8090") + "/v1",
      token: (await Client.login(url, username, initialPassword)).token,
      waitFor,
    });
  }
  if (process.env.AGENTRT_TEST_WEB === "true")
    await checkClients({
      mode: "cloud",
      endpoint: url,
      agentId: agent.id,
      dir,
      token: (await Client.login(url, username, initialPassword)).token,
    });
  await checkDevice(
    url,
    (await Client.login(url, username, initialPassword)).token,
    client,
    agent.id,
    waitFor,
  );
  const proactive = await checkCollaboration(admin, login);

  // There must be no hidden in-process execution, even when the Runtime is unavailable.
  dc("stop", "-t", "3", "agent-worker");
  dc("stop", "-t", "3", "runtime");
  const requestId = crypto.randomUUID();
  await assert.rejects(
    old.submit("local-probe", { requestId }),
    (e) => e.status === 503 || e.status === 502,
  );
  dc("start", "--wait", "--wait-timeout", "90", "runtime");
  // The JVM may still cache the negative DNS response for the stopped container.
  // Verify recovery through the platform before retrying the same command.
  for (let n = 0; ; n++) {
    try {
      await old.snapshot();
      break;
    } catch (e) {
      if (n >= 40 || ![502, 503].includes(e.status)) throw e;
      await sleep(500);
    }
  }
  const queued = await old.submit("local-probe", { requestId });
  const replay = await old.submit("local-probe", { requestId });
  assert.equal(replay.turnId, queued.turnId);
  await sleep(1400);
  assert.equal((await old.run(queued.turnId)).status, "QUEUED");
  const edit = await old.submit("edit first");
  const drop = await old.submit("drop");
  const extra = await old.submit("cancel");
  const revision = (await old.run(edit.turnId)).inputRevision;
  await old.editQueued(edit.turnId, revision, "revised");
  assert.equal((await old.run(edit.turnId)).inputRevision, revision + 1);
  await assert.rejects(old.withdrawQueued(edit.turnId, revision));
  await old.withdrawQueued(
    drop.turnId,
    (await old.run(drop.turnId)).inputRevision,
  );
  const batchKey = crypto.randomUUID();
  const cancelIds = [edit.turnId, extra.turnId];
  const receipt = await old.cancelBatch(cancelIds, batchKey);
  assert.deepEqual(receipt.turnIds, cancelIds);
  assert.deepEqual(await old.cancelBatch(cancelIds, batchKey), receipt);
  const history = await old.history(undefined, 10, "backward");
  assert.ok(history.items.some((m) => m.text === "revised"));
  assert.ok(history.items.every((m) => m.text !== "drop"));
  dc("start", "--wait", "--wait-timeout", "90", "agent-worker");
  await waitFor(queued.turnId, "SUCCEEDED", old);
  assert.equal(
    (await old.snapshot()).turns.find((t) => t.turnId === queued.turnId).input,
    "local-probe",
  );
  const evaluation = await old.evaluation(queued.turnId);
  assert.equal(evaluation.input, "local-probe");
  assert.ok(
    evaluation.operations.some(
      (op) => op.kind === "model" && op.attempts.length > 0,
    ),
  );
  assert.equal((await old.jobs(queued.turnId)).items.length, 0);
  console.log(
    "Queue editing, stale revisions, cancellation, history, diagnostics and evaluation verified",
  );
  console.log(
    "Runtime outage, queued Turn without Agent Worker, single execution after restart verified",
  );
  dc("stop", "-t", "3", "control-plane");
  assert.equal(dc("ps", "--status", "running", "-q", "control-plane"), "");
  const triggerRun = await proactive.session.fireTrigger(
    proactive.triggerId,
    "offline",
  );
  const duplicate = await proactive.session.fireTrigger(
    proactive.triggerId,
    "offline",
  );
  assert.equal(triggerRun.runId, duplicate.runId);
  await waitFor(triggerRun.runId, "SUCCEEDED", proactive.session);
  console.log(
    "Offline trigger, event deduplication and background dispatch verified",
  );
  for (const [selected, marker] of [
    [session, "original-skill-17"],
    [current, "changed-skill-32"],
  ]) {
    const { turnId } = await selected.submit("frozen-skill");
    await waitFor(turnId, "SUCCEEDED", selected);
    const turn = await selected.run(turnId);
    assert.ok(
      JSON.stringify(turn.output).includes(marker),
      JSON.stringify(turn),
    );
  }
  console.log("Frozen skill contents from two releases verified offline");
  const mcp = await session.submit("resource-probe");
  await waitFor(mcp.turnId, "SUCCEEDED");
  assert.match(
    JSON.stringify((await session.run(mcp.turnId)).output),
    /Skill and MCP ready/,
  );
  // Only one replica can receive this Turn. Swap the two during approval to
  // exercise recovery with no access to the original process or Control Plane.
  const replica = (action, id) =>
    execFileSync(
      "docker",
      [action, ...(action === "stop" ? ["-t", "3"] : []), id],
      { env },
    );
  replica("stop", replicas[1]);
  const command = await isolatedSession.submit("durable-probe");
  await waitFor(command.turnId, "WAITING", isolatedSession);
  const pending = (await isolatedSession.snapshot()).interactions[0];
  assert.equal(pending.name, "execute");
  replica("stop", replicas[0]);
  replica("start", replicas[1]);
  dc("stop", "-t", "3", "tool-worker");
  assert.equal(dc("ps", "--status", "running", "-q", "tool-worker"), "");
  await isolatedSession.approve(command.turnId, pending.interactionId, true);
  await sleep(1200);
  assert.notEqual(
    (await isolatedSession.run(command.turnId)).status,
    "SUCCEEDED",
  );
  dc(
    "up",
    "-d",
    "--no-deps",
    "--force-recreate",
    "--wait",
    "--wait-timeout",
    "90",
    "tool-worker",
  );
  assert.equal(dc("ps", "--status", "running", "-q", "control-plane"), "");
  await waitFor(command.turnId, "SUCCEEDED", isolatedSession);
  assert.match(
    JSON.stringify((await isolatedSession.run(command.turnId)).output),
    /Tool result received: durable-ok/,
  );
  console.log(
    "Managed Pi handoff, MCP and approved Sandbox tool after Tool Worker replacement verified offline",
  );
  const inference = await session.submit("local-probe");
  await waitFor(inference.turnId, "SUCCEEDED");
  const snapshot = await session.snapshot();
  assert.equal(snapshot.executionEngine, "agentrt.v1");
  const memory = await session.submit("personal-memory-write");
  await waitFor(memory.turnId, "WAITING");
  await sleep(3800);
  assert.equal((await session.run(memory.turnId)).status, "WAITING");
  console.log(
    "Control Plane offline. Inference succeeded. Memory waiting",
    memory.turnId,
  );
  dc("start", "--wait", "--wait-timeout", "120", "control-plane");
  await waitFor(memory.turnId, "SUCCEEDED");
  const result = await client
    .memory(definition.defaultMemoryStoreIds[0])
    .get("notes/probe.md");
  assert.equal(result.headVersion, 1);
  assert.equal(result.content, "notebook-green-marker");
  let replayed = false;
  for await (const update of session.watch({
    cursor: snapshot.cursor,
    signal: AbortSignal.timeout(10000),
  })) {
    if (update.type === "committed" && update.event.runId === memory.turnId) {
      replayed = true;
      break;
    }
  }
  assert.ok(replayed);
  const points = await session.checkpoints();
  assert.ok(points.length >= 2);
  const origin = Number(points[0].position),
    head = Number(points.at(-1).position);
  const tail = await session.snapshot(undefined, 1);
  assert.equal(tail.windowSize, 1);
  assert.equal(tail.turns.length, 1);
  assert.equal(tail.turns[0].turnId, memory.turnId);
  assert.equal(tail.turns[0].input, "personal-memory-write");
  assert.ok(tail.historyCursor);
  assert.ok(
    (await session.history(tail.historyCursor, 1, "backward")).items.length,
  );
  assert.ok(
    (await client.list()).items.some((s) => s.sessionId === session.sessionId),
  );
  console.log(
    "Summary directory, recent Turn and paged history after control-plane recovery verified",
  );
  const branch = await session.fork(origin);
  assert.notEqual(branch.sessionId, session.sessionId);
  const onBranch = await branch.submit("local-probe");
  await waitFor(onBranch.turnId, "SUCCEEDED", branch);
  await assert.rejects(
    session.restore(origin, origin),
    (e) => e.status === 409,
  );
  const rid = crypto.randomUUID();
  const installed = await session.restore(origin, head, rid);
  assert.ok(installed.position > head);
  assert.deepEqual(await session.restore(origin, head, rid), installed);
  assert.equal((await session.run(memory.turnId)).status, "SUCCEEDED");
  console.log(
    "verified historical fork, stale head rejection and idempotent restore",
  );
  const first = await session.listMessages(undefined, 1);
  assert.equal(first.items[0].role, "user");
  assert.ok(first.cursor);
  const rest = await session.listMessages(first.cursor);
  assert.ok(
    rest.items.some(
      (m) => m.turnId === memory.turnId && m.role === "assistant",
    ),
  );
  assert.ok(
    rest.items.every(
      (m) => !Object.hasOwn(m, "checkpoint") && !Object.hasOwn(m, "epoch"),
    ),
  );
  console.log(
    "Same Turn succeeded. One memory write and SDK replay verified",
    memory.turnId,
  );
}

async function checkCollaboration(admin, login) {
  async function member() {
    const username = "extra-" + crypto.randomUUID().slice(0, 8),
      initialPassword = crypto.randomUUID();
    await admin.call("/api/admin/users", { username, initialPassword });
    return { username, c: await login(username, initialPassword) };
  }
  const { c } = await member(),
    other = await member();
  const { agent, definition } = await c.ensurePersonalAgent({
    model: "fixture",
  });
  const w = c.workspace(definition.workspaceId);
  const shared = await c.createSession({
    agentId: agent.id,
    collaborative: true,
  });
  await assert.rejects(other.c.open(shared.sessionId).snapshot(), (e) =>
    [403, 404].includes(e.status),
  );
  await shared.invite(other.username, "contributor");
  const sharedRun = await other.c.open(shared.sessionId).submit("local-probe");
  for (
    let i = 0;
    i < 45 && (await shared.run(sharedRun.turnId)).status !== "SUCCEEDED";
    i++
  )
    await sleep(500);
  assert.equal((await shared.run(sharedRun.turnId)).status, "SUCCEEDED");
  const viewer = other.c.open(shared.sessionId);
  const reviewTurn = await shared.submit("shared-review-probe");
  let prompt;
  for (let n = 0; n < 50 && !prompt; n++) {
    prompt = (await shared.snapshot()).interactions[0];
    if (!prompt) await sleep(250);
  }
  assert.equal(prompt?.turnId, reviewTurn.turnId);
  const lookup = async () => (await viewer.interactions(reviewTurn.turnId))[0];
  const checkHidden = async () => {
    const hidden = (await viewer.snapshot()).interactions[0];
    assert.equal(hidden.interactionId, prompt.interactionId);
    assert.equal(hidden.canRespond, false);
    assert.deepEqual(hidden.args, {});
    assert.equal((await lookup()).call.arguments, undefined);
    const raw = await viewer.view();
    const item = raw.snapshot.projection.interactions[prompt.interactionId];
    assert.equal(item.canRespond, false);
    assert.equal(item.call.arguments, undefined);
    assert.equal(
      (await viewer.taskTree(reviewTurn.turnId)).tasks[0].pending[0].call
        .arguments,
      undefined,
    );
    await assert.rejects(
      viewer.approve(reviewTurn.turnId, prompt.interactionId, true),
      (e) => e.status === 403,
    );
  };
  await checkHidden();
  await shared.invite(other.username, "approver");
  assert.equal(
    (await lookup()).call.arguments.proposal,
    "Review the shared draft",
  );
  await shared.invite(other.username, "viewer");
  await checkHidden();
  assert.equal(prompt.canRespond, true);
  await shared.approve(reviewTurn.turnId, prompt.interactionId, true);
  for (
    let n = 0;
    n < 50 && (await shared.run(reviewTurn.turnId)).status !== "SUCCEEDED";
    n++
  )
    await sleep(250);
  assert.equal((await shared.run(reviewTurn.turnId)).status, "SUCCEEDED");
  console.log(
    "Shared approval payload and action follow live contributor, approver and viewer grants",
  );
  await w.putSubagent(
    "review",
    "---\ndescription: a review specialist\ntools: [request_review]\n---\nRun review tasks.",
  );
  const revision = await w.publish();
  const current = await c.definition(agent.id);
  await c.adoptWorkspace(
    agent.id,
    definition.workspaceId,
    revision.version,
    current.version,
  );
  const task = await c.createSession({ agentId: agent.id });
  const { turnId } = await task.submit("cancel-agent-probe");

  let seen = false;
  for (let i = 0; i < 45; i++) {
    const t = await task.taskTree(turnId);

    const review = t.tasks.find((x) => x.worker === "review");
    if (!seen && review?.pending.length) {
      const pending = review.pending[0].id;
      const notices = async () =>
        (await c.inbox()).items.filter((x) => x.interactionId === pending);
      for (let n = 0; n < 50 && !(await notices()).length; n++)
        await sleep(250);
      assert.equal((await notices()).length, 1);
      assert.equal((await notices()).length, 1);
      assert.ok(
        !(await other.c.inbox()).items.some((x) => x.interactionId === pending),
      );
      seen = true;
      await task.respondTask(review, review.pending[0].id, true);
    }
    if (t.succeeded === 1 && t.tasks[0].status === "SUCCEEDED") {
      break;
    }
    await sleep(500);
  }
  assert.equal(seen, true);
  assert.equal((await task.run(turnId)).status, "SUCCEEDED");
  console.log("verified shared session, child approval and parent completion");
  await assert.rejects(
    other.c.open(shared.sessionId).evaluation(sharedRun.turnId),
    (e) => e.status === 403,
  );
  const attachChannel = () =>
    other.c.open(shared.sessionId).connectChannel("chat", "gateway-channel");
  const readOnly = new ManagedChannel(await attachChannel());
  const denied = () =>
    readOnly.receive("gateway-channel", "read-only", "local-probe");
  await assert.rejects(denied(), (e) => e.status === 403);
  await shared.invite(other.username, "contributor");
  // A new grant invalidates existing channel bindings.
  await assert.rejects(denied(), (e) => e.status === 401 || e.status === 403);
  const binding = await attachChannel();
  const bot = new ManagedChannel(binding);
  const send = () => bot.receive("gateway-channel", "message-1", "local-probe");
  const message = await send();
  assert.equal((await send()).turnId, message.turnId);
  let lease;
  for (let i = 0; i < 60; i++) {
    lease = await bot.session.claimDelivery(message.turnId);
    if (lease.lease) break;
    await sleep(300);
  }
  assert.ok(lease.lease);
  assert.ok(lease.link.includes(shared.sessionId));
  assert.doesNotMatch(lease.summary, /gateway-channel|local-probe/);
  assert.equal(
    (
      await bot.session.ackDelivery(message.turnId, lease.lease, {
        failed: true,
      })
    ).state,
    "RETRY",
  );
  await sleep(1200);
  const restored = new ManagedChannel(binding);
  const attempts = await Promise.all(
    [bot, restored].map((ch) => ch.session.claimDelivery(message.turnId)),
  );
  const active = attempts.filter((v) => v.lease);
  assert.equal(active.length, 1);
  const ack = () =>
    restored.session.ackDelivery(message.turnId, active[0].lease, {
      receipt: "receipt-1",
    });
  assert.equal((await ack()).state, "DELIVERED");
  assert.equal((await ack()).state, "DELIVERED");
  const sent = (await shared.deliveries()).items.find(
    (item) => item.id === lease.id,
  );
  assert.equal(sent.attempts, 2);
  assert.equal(sent.receipt, "receipt-1");
  console.log(
    "Channel isolation, duplicate submit, retry and unique delivery acknowledgement verified",
  );
  const proactive = await c.createSession({ agentId: agent.id });
  const timer = await proactive.createTrigger({
    kind: "once",
    at: Date.now() + 1000,
    input: "local-probe",
  });
  for (let n = 0; n < 40; n++) {
    const entry = (await proactive.triggers()).find(
      (row) => row.id === timer.id,
    );
    if (
      entry?.lastRunId &&
      (await proactive.run(entry.lastRunId)).status === "SUCCEEDED"
    )
      break;
    await sleep(400);
  }
  assert.equal((await proactive.snapshot()).turns.length, 1);
  assert.equal(
    (await proactive.triggers()).find((row) => row.id === timer.id).state,
    "completed",
  );
  const trigger = await proactive.createTrigger({
    kind: "event",
    input: "local-probe",
  });
  return { session: proactive, triggerId: trigger.id };
}

async function checkDevice(url, token, client, agentId, waitFor) {
  const home = join(dir, "cli"),
    root = join(dir, "paired");
  mkdirSync(root, { mode: 0o700 });
  writeFileSync(join(root, "note.txt"), "paired-file-marker");
  const childEnv = {
    ...env,
    AGENTRT_URL: url,
    AGENTRT_HOME: home,
    AGENTRT_TOKEN: token,
    AGENTRT_AGENT: agentId,
  };
  const cli = (...args) =>
    JSON.parse(
      execFileSync(
        process.execPath,
        ["clients/cli/dist/index.js", "--json", ...args],
        { env: childEnv, encoding: "utf8", timeout: 45000 },
      ),
    );
  const device = cli("device", "pair", "test-laptop", "--root", root);
  assert.ok(device.id && !device.token);
  const view = cli("new", "Paired task", "--device", device.id);
  const session = client.open(view.sessionId);
  assert.equal((await session.snapshot()).deviceId, device.id);
  const { turnId } = cli("send", "device-probe", "--session", view.sessionId);
  let interaction;
  for (let n = 0; n < 150; n++) {
    const snapshot = await session.snapshot();
    const turn = snapshot.turns.find((t) => t.turnId === turnId);
    if (["failed", "succeeded", "canceled"].includes(turn?.status))
      assert.fail(
        "Expected device approval, got " +
          JSON.stringify({
            status: turn.status,
            error: turn.error,
            output: turn.output?.slice(0, 160),
          }),
      );
    interaction = snapshot.interactions.find(
      (i) => i.turnId === turnId && i.name === "device_read_file",
    );
    if (interaction) break;
    await sleep(250);
  }
  assert.ok(interaction, "device approval missing");
  await session.approve(turnId, interaction.interactionId, true);
  let pending;
  for (let n = 0; n < 60; n++) {
    pending = (await client.devices()).find(
      (item) => item.id === device.id,
    )?.pending;
    if (pending === 1) break;
    await sleep(300);
  }
  assert.equal(pending, 1);
  const worker = spawn(
    process.execPath,
    ["clients/cli/dist/index.js", "device", "run", device.id],
    {
      env: { ...env, AGENTRT_HOME: home },
      stdio: ["ignore", "ignore", "inherit"],
    },
  );
  try {
    await waitFor(turnId, "SUCCEEDED", session);
    const reply = (await session.snapshot()).turns.find(
      (t) => t.turnId === turnId,
    );
    assert.match(reply.output, /Device result received/);
    assert.equal(
      cli("turn", turnId, "--session", view.sessionId).runId,
      turnId,
    );
  } finally {
    if (worker.exitCode === null) {
      const stopped = once(worker, "exit");
      worker.kill();
      await stopped;
    }
  }
  await client.revokeDevice(device.id);
  const editor = spawn(process.execPath, ["clients/acp/dist/index.js"], {
    env: childEnv,
    stdio: ["pipe", "pipe", "inherit"],
  });
  const stop = setTimeout(() => editor.kill(), 30000);
  const send = (id, method, params) =>
    editor.stdin.write(
      JSON.stringify({ id, jsonrpc: "2.0", method, params }) + "\n",
    );
  try {
    send(1, "initialize", { protocolVersion: 1 });
    for await (const line of createInterface({ input: editor.stdout })) {
      const rpc = JSON.parse(line);
      assert.ifError(rpc.error);
      if (rpc.id === 1)
        send(2, "session/load", {
          sessionId: view.sessionId,
          cwd: root,
          mcpServers: [],
        });
      if (rpc.id === 2)
        send(3, "_managed/run", { sessionId: view.sessionId, runId: turnId });
      if (rpc.id === 3) {
        assert.equal(rpc.result.status, "SUCCEEDED");
        assert.ok(
          rpc.result.operations.some((o) => o.name === "device_read_file"),
        );
        console.log(
          "CLI paired device, deferred local Hands, SDK approval and ACP diagnostics verified",
        );
        return;
      }
    }
    assert.fail("Editor closed before reading the same run");
  } finally {
    clearTimeout(stop);
    editor.kill();
  }
}
