// Runs only against the isolated native fixture stack. No production endpoints.
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { createInterface } from "node:readline";
import { createRequire } from "node:module";
import {
  mkdirSync,
  mkdtempSync,
  rmSync,
  readFileSync,
  writeFileSync,
} from "node:fs";
import { resolve } from "node:path";
import { ManagedAgentClient } from "../../sdk/agent/typescript/dist/index.js";

const platform = "cloud-agents";
const { chromium, expect } = createRequire(
  resolve(platform, "control-plane/console/package.json"),
)("@playwright/test");
const launcher = "tools/managed-native.sh";
function compose(...args) {
  return execFileSync(launcher, args, {
    encoding: "utf8",
    timeout: 12000,
  }).trim();
}
const address = compose("port", "gateway", "18080");
assert.match(address, /^127\.0\.0\.1:\d+$/);
assert.ok(compose("ps", "-q", "model"));
const url = "http://" + address;
const username = process.env.CONTROL_PLANE_BOOTSTRAP_ADMIN,
  password = process.env.CONTROL_PLANE_BOOTSTRAP_PASSWORD;
const logs = ".artifacts/ma-personal";
mkdirSync(logs, { recursive: true });
const home = mkdtempSync(logs + "/home-");
const env = {
  PATH: process.env.PATH,
  JAVA_HOME: process.env.JAVA_HOME,
  HOME: process.env.HOME,
  AGENTRT_HOME: resolve(home),
  AGENTRT_URL: url,
};
const cli = (...args) =>
  JSON.parse(
    execFileSync(launcher, ["cli", "--json", ...args], {
      env,
      encoding: "utf8",
      timeout: 20000,
      input: args[0] === "login" ? password : undefined,
    }),
  );
const suffix = crypto.randomUUID().slice(0, 8);
const title = "多端协作 · " + suffix;
const browser = await chromium.launch();
const errors = [];
let acp;
async function open(sessionUrl, width) {
  const page = await browser.newPage({ viewport: { width, height: 800 } });
  page.on("pageerror", (e) => errors.push(e.message));
  page.setDefaultTimeout(20000);
  await page.goto(sessionUrl);
  await page.getByLabel("账号").fill(username);
  await page.getByLabel("密码").fill(password);
  await page.getByRole("button", { name: "登录", exact: true }).click();
  await page.locator("header").getByText(title, { exact: true }).waitFor();
  return page;
}
async function editor() {
  acp = spawn(launcher, ["acp"], { env, stdio: ["pipe", "pipe", "inherit"] });
  const lines = createInterface({ input: acp.stdout })[Symbol.asyncIterator]();
  let counter = 0;
  return async (method, params = {}) => {
    const id = ++counter;
    acp.stdin.write(
      JSON.stringify({ jsonrpc: "2.0", method, id, params }) + "\n",
    );
    const updates = [];
    const timer = setTimeout(() => acp.kill(), 30000);
    try {
      for (;;) {
        const { value, done } = await lines.next();
        assert.ok(!done, "ACP exited");
        const message = JSON.parse(value);
        if (message.id === id) {
          assert.ok(!message.error, message.error?.message);
          return { result: message.result, updates };
        }
        if (message.method === "session/update")
          updates.push(message.params.update);
      }
    } finally {
      clearTimeout(timer);
    }
  };
}
try {
  const { token } = await ManagedAgentClient.login(url, username, password);
  const client = await ManagedAgentClient.connect(url, token);
  const { space } = client;
  assert.equal(space.kind, "personal");
  const sandbox = await client.call("/api/environments", {
    name: "Personal-" + suffix,
    type: "local",
  });
  const { agent } = await client.createAgent({
    name: "Personal " + suffix,
    model: "fixture",
    system: "Report the actual tool result.",
    maxIters: 6,
    defaultEnvironmentId: sandbox.id,
    tools: [
      {
        type: "agent_toolset",
        defaultConfig: { enabled: true },
        configs: [
          {
            name: "execute",
            enabled: true,
            permissionPolicy: { type: "always_ask" },
          },
        ],
      },
    ],
  });
  assert.ok(cli("login", "--user", username).authenticated);
  assert.ok(cli("agents").some((a) => a.id === agent.id));
  const { sessionId } = cli("new", title, "--agent", agent.id);
  const session = client.open(sessionId);
  const link =
    url +
    "/personal.html?" +
    new URLSearchParams({
      tenant: space.tenant,
      namespace: space.name,
      session: sessionId,
    });
  console.log("Session", link);
  const desktop = await open(link, 1180);
  const mobile = await open(link, 390);
  assert.equal(
    await mobile.evaluate(() => document.documentElement.scrollWidth),
    390,
  );
  const key = crypto.randomUUID();
  const first = cli("send", "durable-probe", "--request", key);
  assert.equal(
    (await session.submit("durable-probe", { requestId: key })).turnId,
    first.turnId,
  );
  await desktop.getByText("允许一次", { exact: true }).waitFor();
  await mobile.getByText("允许一次", { exact: true }).waitFor();
  const waiting = await session.snapshot();
  assert.equal(waiting.turns.length, 1);
  assert.equal(waiting.interactions[0].turnId, first.turnId);
  console.log("Both clients received the same pending approval");
  await mobile.context().setOffline(true);
  const queued = cli("send", "排队后取消");
  const queuedRow = desktop.locator('[data-turn="' + queued.turnId + '"]');
  await queuedRow.getByText("排队中", { exact: true }).waitFor();
  await queuedRow.getByText("取消任务", { exact: true }).click();
  await queuedRow.getByText("已取消", { exact: true }).waitFor();
  await desktop.getByText("允许一次", { exact: true }).click();
  await expect
    .poll(async () => (await session.snapshot()).interactions.length, {
      timeout: 10000,
    })
    .toBe(0);
  await mobile.context().setOffline(false);
  const result = "Tool result received: durable-ok";
  const seen = new Set();
  let last = BigInt(waiting.sequence);
  for await (const u of session.watch({
    cursor: waiting.cursor,
    sequence: waiting.sequence,
    signal: AbortSignal.timeout(45000),
  })) {
    assert.equal(u.type, "committed");
    const e = u.event;
    assert.equal(BigInt(e.sequence), ++last);
    assert.ok(!seen.has(e.eventId));
    seen.add(e.eventId);
    if (e.type === "run.succeeded" && e.turnId === first.turnId) break;
  }
  assert.equal((await session.run(first.turnId)).status, "SUCCEEDED");
  await mobile
    .getByText(result, { exact: true })
    .waitFor()
    .catch(async (e) => {
      console.error((await mobile.locator("body").innerText()).slice(-400));
      throw e;
    });
  await desktop.getByText(result, { exact: true }).waitFor();
  assert.equal(await mobile.getByText("允许一次", { exact: true }).count(), 0);
  await mobile.reload();
  await mobile.getByText(result, { exact: true }).waitFor();
  assert.equal(
    cli("status").turns.find((t) => t.turnId === first.turnId).output,
    result,
  );
  console.log(
    "Replayed",
    seen.size,
    "ordered events, queued cancellation and browser resume verified",
  );
  const send = async (page, input) => {
    await page.getByLabel("消息", { exact: true }).fill(input);
    await page.getByRole("button", { name: "发送", exact: true }).click();
  };
  await send(mobile, "从移动端继续");
  await desktop.getByText("从移动端继续", { exact: true }).waitFor();
  await desktop
    .getByText("Local model ready.", { exact: true })
    .first()
    .waitFor();
  const rpc = await editor();
  await rpc("initialize", { protocolVersion: 1 });
  const list = await rpc("session/list");
  assert.ok(list.result.sessions.some((s) => s.sessionId === sessionId));
  const loaded = await rpc("session/load", { sessionId });
  assert.ok(loaded.updates.some((u) => u.content?.text === result));
  const prompt = await rpc("session/prompt", {
    sessionId,
    prompt: [{ type: "text", text: "从编辑器继续" }],
  });
  assert.equal(prompt.result.stopReason, "end_turn");
  assert.ok(
    prompt.updates.some((u) => u.content?.text === "Local model ready."),
  );
  await desktop.getByText("从编辑器继续", { exact: true }).waitFor();
  console.log(
    "ACP list, load, prompt and Web Chat cross-client update verified",
  );
  const javaClassPath =
    "sdk/agent/java/target/classes:" +
    readFileSync(logs + "/managed-classpath.txt", "utf8").trim();
  const java = JSON.parse(
    execFileSync(
      "java",
      [
        "-cp",
        javaClassPath,
        "examples/managed/PersonalChat.java",
        sessionId,
        "从 Java SDK 继续",
      ],
      {
        env: {
          ...env,
          AGENTRT_TOKEN: token,
          AGENTRT_TENANT: space.tenant,
          AGENTRT_NAMESPACE: space.name,
        },
        encoding: "utf8",
        timeout: 50000,
      },
    ),
  );
  assert.equal(java.status, "SUCCEEDED");
  await desktop.getByText("从 Java SDK 继续", { exact: true }).waitFor();
  console.log("Java SDK submission and SSE verified");
  await send(desktop, "durable-probe");
  await mobile.getByText("允许一次", { exact: true }).waitFor();
  const pending = cli("status").interactions[0];
  cli("deny", pending.turnId, pending.interactionId);
  await expect
    .poll(async () => (await session.run(pending.turnId)).status, {
      timeout: 15000,
    })
    .toBe("SUCCEEDED");
  assert.equal(
    (await session.snapshot()).tools.find((t) => t.turnId === pending.turnId)
      .status,
    "denied",
  );
  assert.doesNotMatch(
    (await session.run(pending.turnId)).output.content[0].text,
    /durable-ok/,
  );
  await mobile.getByText("已拒绝", { exact: true }).waitFor();
  const content = "Personal Agent · 跨端文件 " + suffix;
  writeFileSync(home + "/notes.txt", content);
  const file = cli("upload", home + "/notes.txt");
  const artifact = cli("publish", file.id);
  assert.equal(artifact.fileId, file.id);
  // The list can render before the post-action snapshot arrives. A visible,
  // enabled download must never lose the click to the previous action.
  const snapshotPath = (u) => u.pathname.endsWith("/v1/sessions/" + sessionId);
  const refresh = Promise.withResolvers();
  const hold = async (route) => {
    await refresh.promise;
    await route.continue();
  };
  const published = mobile.getByRole("button", { name: "notes.txt" });
  await mobile.route(snapshotPath, hold);
  try {
    await mobile.getByText("产物", { exact: true }).click();
    await published.waitFor();
    assert.ok(await published.isDisabled());
  } finally {
    refresh.resolve();
    await mobile.unrouteAll({ behavior: "wait" });
  }
  await expect(published).toBeEnabled();
  const download = mobile.waitForEvent("download");
  await published.click();
  assert.equal(readFileSync(await (await download).path(), "utf8"), content);
  console.log("CLI publication and mobile download verified");
  await desktop.getByRole("button", { name: "新建会话" }).click();
  await desktop.getByLabel("Agent", { exact: true }).selectOption(agent.id);
  await desktop.getByLabel("会话标题").fill("补充指令 · " + suffix);
  await desktop.getByRole("button", { name: "创建会话" }).click();
  await desktop.getByText("想从哪里开始？", { exact: true }).waitFor();
  const created = new URL(desktop.url()).searchParams.get("session");
  assert.ok(created && created !== sessionId);
  await send(desktop, "durable-probe");
  await desktop.getByText("允许一次", { exact: true }).waitFor();
  const task = cli("open", created).interactions[0];
  const extra = cli("send", "把排队问题并入当前任务");
  const conversion = desktop.locator('[data-turn="' + extra.turnId + '"]');
  await conversion.getByRole("button", { name: "改为补充指令" }).click();
  await desktop
    .getByText("补充指令 · 把排队问题并入当前任务", { exact: true })
    .waitFor();
  const updated = cli("status");
  assert.equal(
    updated.notes.filter(
      (n) => n.turnId === task.turnId && n.text === "把排队问题并入当前任务",
    ).length,
    1,
  );
  assert.ok(
    !updated.turns.some(
      (t) => t.turnId === extra.turnId && t.status === "queued",
    ),
  );
  cli("steer", task.turnId, "先检查状态");
  await desktop.getByText("补充指令 · 先检查状态", { exact: true }).waitFor();
  cli("cancel", task.turnId);
  await desktop.getByText("已取消", { exact: true }).first().waitFor();
  await expect
    .poll(async () => (await client.open(created).run(task.turnId)).status, {
      timeout: 15000,
    })
    .toBe("CANCELLED");
  assert.equal((await session.snapshot()).turns.length, 6);
  console.log(
    "Web creation, queued input conversion, CLI steer and cancellation on an isolated second session verified",
  );
  const scope = (await client.spaces()).find((n) => n.kind === "global");
  if (scope) {
    const other = new ManagedAgentClient(url, token, scope);
    await assert.rejects(other.open(sessionId).snapshot(), (e) =>
      [403, 404].includes(e.status),
    );
    assert.ok(!(await other.sessions()).some((s) => s.sessionId === sessionId));
  }
  assert.deepEqual(errors, []);
  console.log("PASS", link);
} finally {
  acp?.kill();
  await browser.close();
  rmSync(home, { recursive: true, force: true });
}
