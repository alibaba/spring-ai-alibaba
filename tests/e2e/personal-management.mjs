// Local native stack only. Exercise an ordinary user without granting admin rights to the clients.
import assert from "node:assert/strict";
import { sharing } from "./personal-sharing.mjs";
import { devices } from "./personal-devices.mjs";
import { execFileSync } from "node:child_process";
import { createRequire } from "node:module";
import {
  mkdirSync,
  mkdtempSync,
  rmSync,
  writeFileSync,
  readFileSync,
} from "node:fs";
import { resolve } from "node:path";
import { ManagedAgentClient as Client } from "../../sdk/agent/typescript/dist/index.js";
const launcher = process.env.AGENTRT_TEST_BUNDLE
  ? resolve(process.env.AGENTRT_TEST_BUNDLE, "run.py")
  : "tools/managed-native.sh";
const compose = (...args) =>
  execFileSync(launcher, args, { encoding: "utf8", timeout: 15000 }).trim();
const addr = compose("port", "gateway", "18080");
assert.match(addr, /^127\.0\.0\.1:\d+$/);
assert.ok(compose("ps", "-q", "model"));
const { chromium, expect } = createRequire(
  resolve("cloud-agents/control-plane/console/package.json"),
)("@playwright/test");
const url = "http://" + addr;
const connect = async (name, password) =>
  Client.connect(url, (await Client.login(url, name, password)).token);
const admin = await connect(
  process.env.CONTROL_PLANE_BOOTSTRAP_ADMIN,
  process.env.CONTROL_PLANE_BOOTSTRAP_PASSWORD,
);
const logs = ".artifacts/ma-personal";
mkdirSync(logs, { recursive: true });
const browser = await chromium.launch();
const home = mkdtempSync(logs + "/p3-");
const username = "personal-" + crypto.randomUUID().slice(0, 8),
  initialPassword = crypto.randomUUID();
const env = {
  PATH: process.env.PATH,
  HOME: process.env.HOME,
  AGENTRT_URL: url,
  AGENTRT_HOME: resolve(home),
};
const cli = (...args) =>
  JSON.parse(
    execFileSync(launcher, ["cli", "--json", ...args], {
      encoding: "utf8",
      env,
      timeout: 20000,
      input: args[0] === "login" ? initialPassword : undefined,
    }),
  );
const errors = [];
const page = await browser.newPage({ viewport: { width: 1140, height: 840 } });
page.setDefaultTimeout(10000);
page.on("pageerror", (e) => errors.push(e.message));
const button = (name) => page.getByRole("button", { name, exact: true });
const field = (name) => page.getByLabel(name, { exact: true });
const dialog = page.getByRole("dialog");
const saved = async () => {
  await dialog.getByRole("status").waitFor();
  await expect(dialog.locator("fieldset")).toBeEnabled();
};
let user;
try {
  ({ user } = await admin.call("/api/admin/users", {
    username,
    initialPassword,
  }));
  const { token } = await Client.login(url, username, initialPassword);
  const c = await Client.connect(url, token);
  assert.equal(c.space.kind, "personal");
  assert.equal((await c.agents()).length, 0);
  assert.ok(cli("login", "--user", username).authenticated);
  await page.goto(url + "/personal.html");
  await field("账号").fill(username);
  await field("密码").fill(initialPassword);
  await button("登录").click();
  await button("创建个人 Agent").waitFor();
  if (process.argv.includes("--delivery-only")) {
    // A legacy notification link and both Console views share the same login.
    await page.getByRole("link", { name: "控制台", exact: true }).click();
    await page.locator('a[href="/personal"]').click();
    await expect(page).toHaveURL(url + "/personal");
    await button("创建个人 Agent").waitFor();
    console.log("Authenticated round trip from legacy Personal link through Console to /personal verified");
    const { delivery } = await import("./personal-delivery.mjs");
    await delivery({
      c,
      admin,
      cli,
      page,
      expect,
      env,
      url,
      launcher,
      home,
      user,
    });
    assert.deepEqual(errors, []);
  } else if (process.argv.includes("--team-only")) {
    const { team } = await import("./personal-team.mjs");
    await team({
      c,
      admin,
      cli,
      page,
      browser,
      expect,
      env,
      url,
      launcher,
      home,
      logs,
      token,
    });
    assert.deepEqual(errors, []);
  } else if (process.argv.includes("--tasks-only")) {
    const { tasks } = await import("./personal-tasks.mjs");
    await tasks({
      c,
      cli,
      admin,
      page,
      expect,
      token,
      env,
      url,
      launcher,
      logs,
      home,
    });
    assert.deepEqual(errors, []);
  } else if (process.argv.includes("--sharing-only")) {
    await sharing({
      token,
      c,
      admin,
      cli,
      page,
      browser,
      expect,
      env,
      url,
      launcher,
      home,
      logs,
    });
    assert.deepEqual(errors, []);
  } else if (process.argv.includes("--devices-only")) {
    await devices({
      c,
      admin,
      cli,
      page,
      expect,
      env,
      url,
      launcher,
      home,
      logs,
    });
    assert.deepEqual(errors, []);
  } else await verifyManagement(c, token);
} catch (e) {
  console.error(
    "Page alerts:",
    await page.getByRole("alert").allTextContents(),
    errors,
  );
  await page.screenshot({ path: logs + "/management-failure.png" });
  throw e;
} finally {
  await browser.close();
  rmSync(home, { recursive: true, force: true });
  if (user?.userId && user.version)
    await admin.call(
      "/api/admin/users/" + user.userId,
      { version: user.version },
      undefined,
      undefined,
      "DELETE",
    );
  await admin.logout();
}

async function verifyManagement(c, token) {
  await Promise.all([
    button("创建个人 Agent").click(),
    c.ensurePersonalAgent(),
    c.ensurePersonalAgent(),
  ]);
  const initial = cli("new", "First session");
  assert.equal(initial.version, 1);
  assert.equal(
    (await turn(c.open(initial.sessionId), "hello")).output,
    "Local model ready.",
  );
  await field("Agent 名称").fill("Helios");
  await field("模型").fill("fixture");
  await field("专属指令").fill("Be concise.");
  await button("保存身份").click();
  await saved();
  await field("Agent 名称").waitFor();
  const { agent, definition: d } = cli("init");
  assert.equal(d.name, "Helios");
  assert.equal(d.workspaceBinding.instructions, "Be concise.");
  assert.equal((await c.agents()).length, 1);
  assert.equal(cli("workspaces").length, 1);
  assert.equal(cli("stores").length, 1);
  assert.ok(d.defaultEnvironmentId);
  const m = c.memory(d.defaultMemoryStoreIds[0]);
  const w = c.workspace(d.workspaceId);
  const old = cli("new", "before publish");
  assert.equal(old.agentId, agent.id);
  assert.equal(old.version, d.version);
  await button("记忆").click();
  await field("记忆内容").fill("personal-blue-marker");
  await button("保存记忆").click();
  await saved();
  assert.equal(
    cli("memory", "get", "profile.md").content,
    "personal-blue-marker",
  );
  await assert.rejects(
    m.put("profile.md", "b".repeat(8193), 1),
    (e) => e.status === 400,
  );
  await assert.rejects(
    m.put("profile.md", "stale", 0),
    (e) => e.status === 409,
  );
  const denied = (e) => [403, 404].includes(e.status);
  await assert.rejects(admin.memory(m.id).get("profile.md"), denied);
  await assert.rejects(admin.workspace(w.id).files(), denied);
  console.log(
    "One personal identity across concurrent onboarding, ownership and memory conflicts verified",
  );
  const file = resolve(home, "SKILL.md");
  const markdown =
    "---\nname: local-skill\ndescription: local-skill-marker\n---\nRead only.";
  writeFileSync(file, markdown);
  cli("skill", "put", "local-skill", file);
  await button("Skill").click();
  await page
    .getByRole("combobox", { name: "Skill", exact: true })
    .selectOption("local-skill");
  await expect(
    page.getByRole("textbox", { name: "SKILL.md", exact: true }),
  ).toHaveValue(markdown);
  await button("MCP").click();
  await field("服务名称").fill("probe");
  await field("服务地址").fill("http://model:8090/mcp");
  await page
    .getByRole("combobox", { name: "工具权限", exact: true })
    .selectOption("always_allow");
  await button("保存草稿").click();
  await saved();
  assert.equal(cli("mcp", "list")[0].name, "probe");
  await button("工作区").click();
  await field("文件路径").fill("AGENTS.md");
  await field("文件内容").fill("Use the named tools.");
  await button("保存草稿").click();
  await saved();
  await field("文件路径").waitFor();
  assert.equal(cli("agent", "show").version, d.version);
  await button("发布并应用").click();
  await expect(dialog.getByRole("status")).toContainText("工作区已应用");
  await field("文件路径").waitFor();
  const latest = cli("agent", "show");
  assert.equal(latest.version, d.version + 1);
  assert.equal(latest.workspaceBinding.version, 2);
  assert.match(latest.system, /Use the named tools./);
  assert.equal((await c.open(old.sessionId).snapshot()).version, d.version);
  assert.equal((await w.revisions())[0].version, 2);
  assert.equal(
    cli("workspace", "read", "AGENTS.md").content,
    "Use the named tools.",
  );
  await page.setViewportSize({ width: 390, height: 800 });
  assert.ok(await dialog.evaluate((d) => d.scrollWidth <= d.clientWidth));
  await page.screenshot({ path: logs + "/workspace.png" });
  await button("关闭设置").click();
  await page.setViewportSize({ width: 1140, height: 840 });
  async function turn(s, input) {
    const key = crypto.randomUUID();
    const { turnId } = cli(
      "send",
      input,
      "--session",
      s.sessionId,
      "--request",
      key,
    );
    assert.equal((await s.receipt(key)).result.runId, turnId);
    await expect
      .poll(async () => (await s.run(turnId)).status, { timeout: 22000 })
      .toBe("SUCCEEDED");
    return (await s.snapshot()).turns.find((t) => t.turnId === turnId);
  }
  const create = (title) => c.createSession({ agentId: agent.id, title });
  const a = await create("Memory A");
  assert.equal((await turn(a, "resource-probe")).output, "Skill and MCP ready");
  assert.equal((await a.snapshot()).tools[0].status, "succeeded");
  assert.equal(
    (await turn(a, "personal-profile-probe")).output,
    "Preference loaded",
  );
  assert.equal((await turn(a, "durable-probe")).output, "Local model ready.");
  assert.ok(!(await a.snapshot()).tools.some((t) => t.name === "execute"));
  const written = await turn(a, "personal-memory-write");
  assert.ok(
    (await a.snapshot()).tools.some(
      (t) =>
        t.turnId === written.turnId &&
        t.name === "memory" &&
        t.status === "succeeded",
    ),
  );
  assert.equal(
    (await m.get("notes/probe.md")).content,
    "notebook-green-marker",
  );
  const b = await create("Memory B");
  assert.equal((await turn(b, "personal-memory-read")).output, "Memory read");
  assert.equal((await m.get("notes/probe.md")).headVersion, 1);
  const cp =
    "sdk/agent/java/target/classes:" +
    readFileSync(logs + "/managed-classpath.txt", "utf8").trim();
  execFileSync(
    "java",
    ["-cp", cp, "tests/e2e/ManagedResourcesProbe.java", agent.id, b.sessionId],
    {
      timeout: 30000,
      env: {
        ...env,
        JAVA_HOME: process.env.JAVA_HOME,
        AGENTRT_TOKEN: token,
        AGENTRT_NAMESPACE: c.space.name,
        AGENTRT_TENANT: c.space.tenant,
      },
    },
  );
  console.log(
    "Java SDK read the same identity, session, Skill, MCP, workspace files and memory",
  );
  console.log(
    "Published Skill + MCP, version pinning and real cross-session memory tool calls verified",
  );
  await m.put("profile.md", "changed", 1);
  await assert.rejects(m.delete("profile.md", 1), (e) => e.status === 409);
  assert.equal(cli("memory", "versions", "profile.md").length, 2);
  assert.equal(
    (await turn(await create("New profile"), "personal-profile-probe")).output,
    "No preference",
  );
  assert.equal(
    (await turn(a, "personal-profile-probe")).output,
    "Preference loaded",
  );
  cli("memory", "delete", "profile.md", "--yes");
  await assert.rejects(m.get("profile.md"), denied);
  assert.equal(
    (await turn(await create("After forget"), "personal-profile-probe")).output,
    "No preference",
  );
  await button("刷新会话").click();
  await page.getByRole("button", { name: /Memory B/ }).click();
  await page.getByText("Memory read", { exact: true }).waitFor();
  await button("会话管理").click();
  await field("会话名称").fill("Branch source");
  await button("重命名").click();
  await page.locator("header").getByText("Branch source").waitFor();
  const { snapshot, capabilities } = await b.bootstrap();
  assert.ok(capabilities.fork && snapshot.cursor);
  assert.ok((await b.listMessages()).items.length);
  assert.equal((await b.listRuns()).items.length, 1);
  const first = Number((await b.checkpoints()).at(-1).position);
  await button("会话管理").click();
  await button("检查点").click();
  await button("创建分支").first().click();
  await dialog.waitFor({ state: "hidden" });
  const id = new URL(page.url()).searchParams.get("session");
  assert.notEqual(id, b.sessionId);
  const fork = c.open(id);
  const branch = await fork.snapshot();
  assert.ok(branch.createdAt > 0);
  assert.equal(branch.version, latest.version);
  await turn(fork, "branch only");
  await turn(b, "original only");
  const head = Number((await b.checkpoints()).at(-1).position);
  assert.ok(head > first);
  await assert.rejects(b.restore(first, first), (e) => e.status === 409);
  await b.restore(first, head);
  await turn(b, "after restore");
  assert.equal((await fork.snapshot()).turns.length, 1);
  const budget = await fork.budget();
  await fork.setBudget(150, budget.revision);
  assert.equal((await fork.budget()).maxModelCalls, 150);
  await fork.lifecycle("archived");
  assert.ok(cli("list", "--archived").some((r) => r.sessionId === id));
  await fork.lifecycle("active");
  assert.ok(cli("list").some((r) => r.sessionId === id));
  const store = cli("memory", "create-store", "Extra notes");
  const mounted = cli("memory", "bind", store.id).definition;
  assert.deepEqual(mounted.defaultMemoryStoreIds, [m.id, store.id]);
  cli("memory", "unbind", store.id, "--yes");
  assert.deepEqual(cli("agent", "show").defaultMemoryStoreIds, [m.id]);
  cli("mcp", "remove", "probe", "--yes");
  cli("skill", "remove", "local-skill", "--yes");
  assert.equal(cli("skill", "list").length, 0);
  assert.equal(cli("mcp", "list").length, 0);
  const applied = cli("workspace", "apply").definition;
  assert.equal(applied.workspaceBinding.version, 3);
  assert.equal(
    (await turn(await create("Unpublished tools"), "resource-probe")).output,
    "Local model ready.",
  );
  assert.equal((await turn(b, "resource-probe")).output, "Skill and MCP ready");
  console.log(
    "Default onboarding, additional store binding, removal and old-session tool retention verified",
  );
  assert.deepEqual(errors, []);
  console.log(
    "Profile update and forgetting, Web branch, stale restore rejection, budget and archive round trip verified",
  );
}
