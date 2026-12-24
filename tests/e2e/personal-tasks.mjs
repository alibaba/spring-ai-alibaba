// Copyright 2024-2026 the original author or authors. Apache-2.0.
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { execFileSync, spawn } from "node:child_process";
import { createInterface } from "node:readline";

async function editorApproval(launcher, env, sessionId) {
  const child = spawn(launcher, ["acp"], {
    env,
    stdio: ["pipe", "pipe", "inherit"],
  });
  const timeout = setTimeout(() => child.kill(), 45000);
  const send = (m) =>
    child.stdin.write(JSON.stringify({ jsonrpc: "2.0", ...m }) + "\n");
  let reviews = 0;
  try {
    const lines = createInterface({ input: child.stdout });
    send({ id: 1, method: "initialize", params: { protocolVersion: 1 } });
    for await (const line of lines) {
      const m = JSON.parse(line);
      assert.ifError(m.error);
      if (m.method === "session/request_permission") {
        assert.equal(m.params.sessionId, sessionId);
        assert.match(m.params.toolCall.title, /review.*request_review/);
        reviews++;
        send({
          id: m.id,
          result: { outcome: { outcome: "selected", optionId: "allow" } },
        });
      } else if (m.id === 1) {
        send({ id: 2, method: "session/load", params: { sessionId } });
      } else if (m.id === 2) {
        send({
          id: 3,
          method: "session/prompt",
          params: {
            sessionId,
            prompt: [{ type: "text", text: "cancel-agent-probe" }],
          },
        });
      } else if (m.id === 3) {
        assert.equal(m.result.stopReason, "end_turn");
        assert.equal(reviews, 1);
        return m.result._meta.turnId;
      }
    }
    assert.fail("ACP terminated before completing the subagent approval");
  } finally {
    clearTimeout(timeout);
    child.kill();
  }
}

export async function tasks({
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
}) {
  const { agent, definition } = cli(
    "init",
    "Research router",
    "--model",
    "fixture",
  );
  const w = c.workspace(definition.workspaceId);
  for (const name of ["research", "review"]) {
    const tool = name === "review" ? "[request_review]" : "[]";
    await w.putSubagent(
      name,
      `---\ndescription: a ${name} specialist\ntools: ${tool}\n---\nRun ${name} tasks.`,
    );
  }
  assert.deepEqual(cli("subagent", "list").sort(), ["research", "review"]);
  cli("workspace", "apply");
  const s = await c.createSession({
    agentId: agent.id,
    title: "Parallel research",
  });
  const sid = s.sessionId;
  const poll = (f) =>
    expect.poll(f, { timeout: 65000, intervals: [250, 400, 700] });
  const first = await s.submit("parallel-agent-probe");
  console.log("session", sid, "turn", first.turnId);
  const tree = () => s.taskTree(first.turnId);
  let overlap = false;
  await poll(async () => {
    const t = await tree();
    if (
      t.pending === 1 &&
      t.tasks.some((x) => x.worker === "research" && x.status === "RUNNING")
    )
      overlap = true;
    return t.pending === 1 && t.failed === 1;
  }).toBe(true);
  assert.ok(
    overlap,
    "expected a running worker and a second worker waiting on review",
  );
  const [review] = (await tree()).tasks.filter((x) => x.worker === "review");
  const interaction = review.pending[0].id;
  const notices = async () =>
    (await c.inbox()).items.filter((x) => x.interactionId === interaction);
  const [item] = await notices();
  assert.ok(item?.unread && item.canRespond);
  assert.equal((await notices()).length, 1);
  assert.ok(!(await admin.inbox()).items.some((x) => x.sessionId === sid));
  const other = await c.createSession({
    agentId: agent.id,
    title: "Trigger target",
  });
  await assert.rejects(other.respondTask(review, interaction, true), (e) =>
    [400, 403, 404].includes(e.status),
  );
  await assert.rejects(
    c.open(review.sessionId).approve(review.runId, interaction, true),
    (e) => e.status === 403,
  );
  console.log(
    "Parallel workers, partial failure, one pending review and root authorization verified",
  );
  if (process.env.AGENTRT_TEST_RESTART === "1") {
    const scheduled = await c.createSession({
      agentId: agent.id,
      title: "Resume timer",
    });
    const once = await scheduled.createTrigger({
      kind: "once",
      at: Date.now() + 5000,
      input: "Scheduled while offline",
    });
    execFileSync(
      launcher,
      ["up", "-d", "--force-recreate", "--no-deps", "--wait", "agent-service"],
      { timeout: 180000, stdio: "inherit" },
    );
    await poll(async () => {
      try {
        return (await notices()).length;
      } catch {
        return -1;
      }
    }).toBe(1);
    assert.equal(
      (await tree()).tasks.find((t) => t.worker === "research").status,
      "FAILED",
    );
    assert.equal((await notices())[0].id, item.id);
    await poll(
      async () =>
        (await scheduled.triggers()).find((t) => t.id === once.id)?.state,
    ).toBe("completed");
    const wake = (await scheduled.triggers())[0].lastRunId;
    await poll(async () => (await scheduled.run(wake)).status).toBe(
      "SUCCEEDED",
    );
    assert.deepEqual(
      (await scheduled.snapshot()).turns.map((t) => t.turnId),
      [wake],
    );
    console.log("One scheduled Turn survived replacement without redelivery");
    console.log(
      "Agent Service replacement retained failed sibling and pending child",
    );
  }
  cli("inbox", "read", item.id);
  assert.equal((await notices())[0].unread, false);
  const editor = execFileSync(launcher, ["acp"], {
    env: { ...env, AGENTRT_AGENT: agent.id },
    encoding: "utf8",
    timeout: 20000,
    input: [
      { id: 1, method: "initialize", params: { protocolVersion: 1 } },
      { id: 2, method: "_managed/inbox", params: {} },
    ]
      .map((m) => JSON.stringify({ jsonrpc: "2.0", ...m }) + "\n")
      .join(""),
  });
  const response = editor
    .trim()
    .split("\n")
    .map((line) => JSON.parse(line))
    .find((m) => m.id === 2);
  assert.ok(response.result.items.some((n) => n.id === item.id && !n.unread));
  const cp =
    "sdk/agent/java/target/classes:" +
    readFileSync(logs + "/managed-classpath.txt", "utf8").trim();
  execFileSync(
    "java",
    [
      "-cp",
      cp,
      "tests/e2e/ManagedTasksProbe.java",
      sid,
      first.turnId,
      interaction,
    ],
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
  console.log("CLI, ACP and Java SDK resolved the same pending child");
  await page.goto(url + "/personal.html?session=" + other.sessionId);
  const click = (name) =>
    page.getByRole("button", { name, exact: true }).click({ timeout: 12000 });
  await page.getByText("1 待办", { exact: true }).waitFor({ timeout: 15000 });
  await click("任务中心");
  await page
    .locator(".task-link")
    .filter({ hasText: "Parallel research" })
    .click({ timeout: 10000 });
  await page.getByText("失败原因", { exact: true }).waitFor({ timeout: 10000 });
  await page.screenshot({ path: logs + "/task-tree.png" });
  await click("同意子任务");
  await page.getByText("已同意", { exact: true }).waitFor({ timeout: 10000 });
  await click("关闭设置");
  await poll(async () => (await s.run(first.turnId)).status).toBe("SUCCEEDED");
  const done = await tree();
  assert.equal(done.failed, 1);
  assert.equal(done.succeeded, 1);
  assert.equal(done.tasks.length, 3);
  assert.equal((await notices()).length, 0);
  console.log(
    "child outcomes",
    done.tasks.map((x) => [
      x.worker,
      x.status,
      JSON.stringify(x.output)?.includes("Review recorded"),
    ]),
  );
  assert.match(
    JSON.stringify(done.tasks.find((t) => t.worker === "review").output),
    /Review recorded/,
  );
  assert.match(JSON.stringify(done.tasks[0].output), /FAILED/);
  assert.match(JSON.stringify(done.tasks[0].output), /Review recorded/);
  console.log("Root resumed and summarized failed and successful results");
  const back = await s.submit("detached-agent-probe");
  const getJob = async () =>
    (await s.taskTree(back.turnId)).tasks.find((x) => x.detached);
  await poll(async () => (await s.run(back.turnId)).status).toBe("SUCCEEDED");
  await poll(async () => (await getJob())?.pending.length).toBe(1);
  const job = await getJob();
  const follow = await s.submit("inspect-job-probe " + job.sessionId);
  await poll(async () => (await s.run(follow.turnId)).status).toBe("SUCCEEDED");
  const inspection = (await s.snapshot()).turns.find(
    (t) => t.turnId === follow.turnId,
  ).output;
  assert.equal(
    inspection.split(job.sessionId).length - 1,
    2,
    "list_jobs and get_job should both identify the waiting child",
  );
  await s.steerTask(job, "Keep the original scope.");
  console.log(
    "Router inspected the background job and a new child instruction was accepted",
  );
  cli("task", "approve", job.sessionId, job.pending[0].id, "--session", sid);
  await poll(async () => !!(await getJob())?.reportRunId).toBe(true);
  const report = (await getJob()).reportRunId;
  await poll(async () => (await s.run(report)).status).toBe("SUCCEEDED");
  assert.equal(
    (await s.snapshot()).turns.filter(
      (t) => t.output === "Router received background evidence",
    ).length,
    1,
  );
  console.log(
    "Background job completed in a separate reporting Turn without blocking the router",
  );
  const cancel = await s.submit("cancel-agent-probe");
  await poll(async () => (await s.taskTree(cancel.turnId)).pending).toBe(1);
  await s.cancel(cancel.turnId);
  await poll(async () => (await s.taskTree(cancel.turnId)).cancelled).toBe(1);
  console.log("Parent cancellation propagated");
  const approved = await editorApproval(
    launcher,
    { ...env, AGENTRT_AGENT: agent.id },
    sid,
  );
  const approvedTree = await s.taskTree(approved);
  assert.equal(approvedTree.succeeded, 1);
  assert.match(JSON.stringify(approvedTree.tasks[0].output), /Review recorded/);
  console.log("ACP approved the child and received the root response");
  const at = Date.now() + 1500;
  const timer = await other.createTrigger({
    kind: "once",
    at,
    input: "Wake me",
  });
  await poll(
    async () => (await other.triggers()).find((t) => t.id === timer.id)?.state,
  ).toBe("completed");
  assert.equal((await other.snapshot()).turns.length, 1);
  const event = await other.createTrigger({
    kind: "event",
    input: "Process event",
  });
  const deliveries = await Promise.all([
    other.fireTrigger(event.id, "delivery-1", "test"),
    other.fireTrigger(event.id, "delivery-1", "test"),
  ]);
  assert.equal(deliveries[0].runId, deliveries[1].runId);
  await other.disableTrigger(event.id);
  await assert.rejects(
    other.fireTrigger(event.id, "delivery-2"),
    (e) => e.status === 403,
  );
  const recurring = await other.createTrigger({
    kind: "interval",
    at: Date.now() + 500,
    everyMs: 2800,
    input: "Scheduled update",
  });
  await poll(
    async () => (await other.snapshot()).turns.length,
  ).toBeGreaterThanOrEqual(4);
  await other.disableTrigger(recurring.id);
  const count = (await other.snapshot()).turns.length;
  await new Promise((resolve) => setTimeout(resolve, 4100));
  assert.equal((await other.snapshot()).turns.length, count);
  assert.equal((await c.inbox({ notifications: false })).notifications, false);
  assert.equal(cli("inbox", "on").notifications, true);
  await page.goto(url + "/personal.html?session=" + other.sessionId);
  await page
    .getByRole("button", { name: "会话管理", exact: true })
    .waitFor({ timeout: 15000 });
  await click("任务中心");
  await click("自动化");
  await page.getByLabel("触发方式").selectOption("event");
  await page.getByLabel("自动化指令").fill("Web trigger");
  await click("创建自动化");
  await page
    .getByText("Web trigger", { exact: true })
    .waitFor({ timeout: 10000 });
  const created = cli("trigger", "list", "--session", other.sessionId).find(
    (t) => t.input === "Web trigger",
  );
  assert.ok(created);
  cli("trigger", "fire", created.id, "web-msg-1", "--session", other.sessionId);
  await poll(
    async () =>
      !!(await other.triggers()).find((t) => t.id === created.id)?.lastRunId,
  ).toBe(true);
  await page
    .locator(".task-root")
    .filter({ hasText: "Web trigger" })
    .getByRole("button", { name: "停用" })
    .click();
  await click("关闭设置");
  console.log(
    "One-shot timer, recurring schedule, disable, external event deduplication and notification preference verified",
  );
}
