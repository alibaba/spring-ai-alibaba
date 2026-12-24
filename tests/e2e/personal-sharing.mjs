// Copyright 2024-2026 the original author or authors. Apache-2.0.
import assert from "node:assert/strict";
import {
  ManagedAgentClient,
  ManagedChannel,
} from "../../sdk/agent/typescript/dist/index.js";
import { execFileSync } from "node:child_process";
import { resolve } from "node:path";
import { readFileSync, statSync } from "node:fs";

export async function sharing({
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
}) {
  const cleanup = [];
  const user = async () => {
    const name = "member-" + crypto.randomUUID().slice(0, 8),
      password = crypto.randomUUID();
    const { user: record } = await admin.call("/api/admin/users", {
      username: name,
      initialPassword: password,
    });
    cleanup.push(record);
    const { token } = await ManagedAgentClient.login(url, name, password);
    return {
      name,
      password,
      id: record.userId,
      client: await ManagedAgentClient.connect(url, token),
    };
  };
  const rejected = (e) => [401, 403, 404].includes(e.status);
  const poll = (fn) =>
    expect.poll(fn, { timeout: 40000, intervals: [250, 500, 1000] });
  try {
    const { agent, definition } = cli(
      "init",
      "Private assistant",
      "--model",
      "fixture",
    );
    const store = definition.defaultMemoryStoreIds[0];
    const a = await user(),
      b = await user(),
      d = await user();
    await c.memory(store).put("profile.md", "personal-blue-marker", 0);
    const original = await c.createSession({ agentId: agent.id });
    await assert.rejects(original.invite(a.name, "viewer"), rejected);
    for (const privateOptions of [
      { deviceId: "device_other" },
      { memoryStoreIds: [store] },
      { vaultIds: ["private-vault"] },
      { metadata: { source: "personal" } },
      { agentOverrides: { system: "personal" } },
    ]) {
      await assert.rejects(
        c.createSession({
          agentId: agent.id,
          collaborative: true,
          ...privateOptions,
        }),
        (e) => [400, 403].includes(e.status),
      );
    }
    const shared = cli("new", "Shared discussion", "--shared");
    const sid = shared.sessionId;
    assert.ok(shared.collaborative && shared.role === "owner");
    const owner = c.open(sid),
      viewer = a.client.open(sid),
      writer = b.client.open(sid),
      reviewer = d.client.open(sid);
    await assert.rejects(viewer.snapshot(), rejected);
    cli("invite", a.name, "viewer", "--session", sid);
    await owner.invite(b.name, "contributor");
    const cp =
      "sdk/agent/java/target/classes:" +
      readFileSync(logs + "/managed-classpath.txt", "utf8").trim();
    execFileSync(
      "java",
      ["-cp", cp, "tests/e2e/ManagedSharingProbe.java", sid, d.name, d.id],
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
      "Java SDK verified invitations, membership, scoped channel issuance and revocation",
    );
    assert.equal((await owner.members()).members.length, 3);
    assert.equal((await viewer.snapshot()).role, "viewer");
    assert.deepEqual(
      (await a.client.sessions()).map((v) => v.sessionId),
      [sid],
    );
    await assert.rejects(
      a.client.open(original.sessionId).snapshot(),
      rejected,
    );
    await assert.rejects(b.client.memory(store).get("profile.md"), rejected);
    await assert.rejects(writer.invite(a.name, "approver"), rejected);
    await assert.rejects(viewer.submit("viewer denied"), rejected);
    await assert.rejects(reviewer.submit("approver denied"), rejected);
    await assert.rejects(writer.request("files"), rejected);
    await assert.rejects(
      writer.request("lifecycle", { state: "archived" }),
      rejected,
    );
    await assert.rejects(owner.request("fork", {}), rejected);
    console.log(
      "Private resources and owner controls isolated. Three invited identities discovered the shared session.",
    );
    const wait = async (id) =>
      poll(async () => (await owner.run(id)).status).toBe("SUCCEEDED");
    const marker = await writer.submit("personal-profile-probe");
    await wait(marker.turnId);
    assert.equal(
      (await owner.snapshot()).turns.find((t) => t.turnId === marker.turnId)
        .output,
      "No preference",
    );
    const tools = await writer.submit("shared-tools-probe");
    await wait(tools.turnId);
    const snap = await viewer.snapshot();
    const turn = snap.turns.find((t) => t.turnId === tools.turnId);
    assert.equal(turn.author.username, b.name);
    assert.deepEqual(JSON.parse(turn.output), ["request_review"]);
    const binding = await writer.connectChannel("chat", "user_42");
    const bot = new ManagedChannel(binding);
    await assert.rejects(bot.session.members(), rejected);
    assert.throws(() => bot.receive("other", "evt-1", "x"), rejected);
    const receipt = await bot.receive(
      "user_42",
      "evt-1",
      "shared-review-probe",
    );
    assert.equal(
      (await bot.receive("user_42", "evt-1", "shared-review-probe")).turnId,
      receipt.turnId,
    );
    await poll(
      async () => (await reviewer.snapshot()).interactions.length,
    ).toBe(1);
    const request = (await reviewer.snapshot()).interactions[0];
    assert.equal(request.name, "request_review");
    await assert.rejects(
      writer.approve(request.turnId, request.interactionId, true),
      rejected,
    );
    await assert.rejects(
      viewer.approve(request.turnId, request.interactionId, true),
      rejected,
    );
    const reviewChannel = new ManagedChannel(
      await reviewer.connectChannel("inbox", "approver_1"),
    );
    if (process.env.AGENTRT_TEST_RESTART === "1") {
      const instance = () =>
        execFileSync(launcher, ["ps", "-q", "agent-service"], {
          encoding: "utf8",
        }).trim();
      const previous = instance();
      assert.ok(previous);
      execFileSync(
        launcher,
        [
          "up",
          "-d",
          "--force-recreate",
          "--no-deps",
          "--wait",
          "agent-service",
        ],
        { timeout: 120000, stdio: "inherit" },
      );
      assert.notEqual(instance(), previous);
      await poll(async () => {
        try {
          return (await reviewChannel.session.snapshot()).interactions[0]
            ?.interactionId;
        } catch {
          return undefined;
        }
      }).toBe(request.interactionId);
      assert.equal((await viewer.snapshot()).role, "viewer");
      assert.equal(
        (await bot.receive("user_42", "evt-1", "shared-review-probe")).turnId,
        receipt.turnId,
      );
      console.log(
        "Replaced Agent Service during review. Same Turn, pending approval, membership and both channel grants recovered",
      );
    }
    const decisions = await Promise.allSettled([
      reviewChannel.decide(
        "approver_1",
        "answer-1",
        request.turnId,
        request.interactionId,
        true,
      ),
      owner.approve(request.turnId, request.interactionId, false),
    ]);
    assert.equal(
      decisions.filter((r) => r.status === "fulfilled").length,
      1,
      JSON.stringify(decisions),
    );
    await wait(request.turnId);
    const after = await bot.session.snapshot();
    assert.equal(
      after.turns.filter((t) => t.turnId === receipt.turnId).length,
      1,
    );
    assert.equal(
      after.turns.find((t) => t.turnId === receipt.turnId).author.channel,
      "chat",
    );
    assert.equal(after.interactions.length, 0);
    console.log(
      "Two channel identities, duplicate delivery, actor attribution and competing approvals verified",
    );
    // Exercise the internal hop locally. Go separately verifies the provider and sender pairing.
    const dm = localDM(launcher, sid, b);
    dm(a, "submit", { input: "viewer denied" }, undefined, 403);
    const msg = "channel:" + crypto.randomUUID();
    const { runId } = dm(b, "submit", { input: "shared-review-probe" }, msg);
    assert.ok(runId);
    assert.equal(
      dm(b, "submit", { input: "shared-review-probe" }, msg).runId,
      runId,
    );
    await poll(
      async () => (await reviewer.snapshot()).interactions.length,
    ).toBe(1);
    const latest = dm(d, "observe", {});
    assert.equal(latest.turn.runId, runId);
    const [pending] = latest.pending;
    assert.equal(pending.call.name, "request_review");
    assert.ok(pending.id && pending.call.arguments.proposal);
    dm(d, "respond", { runId, interactionId: pending.id, response: true });
    await wait(runId);
    assert.equal(dm(d, "observe", { runId }).turn.status, "SUCCEEDED");
    assert.equal(
      (await owner.snapshot()).turns.find((t) => t.turnId === runId).author
        .channel,
      "dingtalk",
    );
    console.log(
      "Local paired-channel bridge verified submit, retry, latest status, approval and viewer denial",
    );
    const file = resolve(home, "bridge.json");
    const conn = cli(
      "channel",
      "connect",
      "bridge",
      "dm_5",
      "--out",
      file,
      "--session",
      sid,
    );
    assert.equal(statSync(file).mode & 0o777, 0o600);
    const status = JSON.parse(
      execFileSync(launcher, ["cli", "--json", "channel", "status", file], {
        env: { ...env, AGENTRT_HOME: resolve(home, "no-login") },
      }),
    );
    assert.equal(status.sessionId, sid);
    await owner.disconnectChannel(conn.id);
    await writer.disconnectChannel(binding.id);
    await assert.rejects(bot.session.snapshot(), rejected);
    const other = new ManagedChannel(
      await writer.connectChannel("chat", "user_42"),
    );
    await owner.revoke(b.id);
    dm(b, "authorize", {}, undefined, 403);
    await assert.rejects(other.session.snapshot(), rejected);
    await assert.rejects(writer.submit("old grant"), rejected);
    await owner.invite(b.name, "viewer", Date.now() + 3000);
    assert.equal((await writer.snapshot()).role, "viewer");
    await assert.rejects(other.session.snapshot(), rejected);
    await poll(async () => {
      try {
        await writer.snapshot();
        return false;
      } catch (e) {
        return rejected(e);
      }
    }).toBe(true);
    console.log("Channel removal, member revocation and grant expiry verified");
    await browserCheck({
      page,
      browser,
      owner,
      viewer,
      a,
      d,
      sid,
      url,
      expect,
      poll,
      logs,
    });
    assert.equal(
      (await a.client.sessions()).some(
        (x) => x.sessionId === original.sessionId,
      ),
      false,
    );
  } finally {
    for (const account of cleanup)
      await admin.call(
        "/api/admin/users/" + account.userId,
        { version: account.version },
        undefined,
        undefined,
        "DELETE",
      );
  }
}

async function browserCheck({
  page,
  browser,
  owner,
  viewer,
  a,
  d,
  sid,
  url,
  expect,
  poll,
  logs,
}) {
  const as = async (account) => {
    const p = await browser.newPage({ viewport: { width: 1140, height: 830 } });
    p.setDefaultTimeout(11000);
    await p.goto(url + "/personal.html?session=" + sid);
    await p.getByLabel("账号", { exact: true }).fill(account.name);
    await p.getByLabel("密码", { exact: true }).fill(account.password);
    await p.getByRole("button", { name: "登录", exact: true }).click();
    return p;
  };
  const view = await as(a),
    approval = await as(d);
  try {
    await view.getByText("shared-tools-probe", { exact: true }).waitFor();
    await view.getByText(/共享会话 · 查看者/).waitFor();
    await view.getByRole("button", { name: "与我共享", exact: true }).click();
    assert.equal(await view.getByLabel("消息", { exact: true }).count(), 0);
    await approval.getByText(/共享会话 · 审批者/).waitFor();
    const ask = await owner.submit("shared-review-probe");
    await view
      .locator('[data-turn="' + ask.turnId + '"]')
      .getByText("等待有权限的成员审批")
      .waitFor();
    assert.equal(
      await view.getByRole("button", { name: "允许一次" }).count(),
      0,
    );
    await approval.getByRole("button", { name: "允许一次" }).click();
    await poll(async () => (await viewer.run(ask.turnId)).status).toBe(
      "SUCCEEDED",
    );
    await page.goto(url + "/personal.html?session=" + sid);
    await page.getByText(/共享会话 · 所有者/).click();
    await page.getByText(a.name, { exact: true }).waitFor();
    await page.screenshot({ path: logs + "/share-owner.png" });
    await page
      .locator(".participation .row")
      .filter({ hasText: a.name })
      .getByRole("button", { name: "撤销访问" })
      .click();
    await expect(
      view.getByText("shared-tools-probe", { exact: true }),
    ).toHaveCount(0, { timeout: 12000 });
    await assert.rejects(viewer.listMessages(), (e) => e.status === 403);
    const fresh = await owner.submit("after access was revoked");
    await poll(async () => (await owner.run(fresh.turnId)).status).toBe(
      "SUCCEEDED",
    );
    assert.equal(await view.getByText("after access was revoked").count(), 0);
    await page.getByRole("button", { name: "新建会话", exact: true }).click();
    await page.getByLabel("创建共享会话").check();
    await page.getByLabel("会话标题").fill("New shared session");
    await page.getByRole("button", { name: "创建会话", exact: true }).click();
    await page.getByText(/共享会话 · 所有者/).click();
    await page.getByLabel("成员账号").fill(a.name);
    await page.getByLabel("成员角色").selectOption("contributor");
    await page.getByRole("button", { name: "邀请成员" }).click();
    await page
      .locator(".participation b")
      .filter({ hasText: a.name })
      .first()
      .waitFor();
    console.log(
      "Separate browsers verified role-based UI, sign-off, immediate stream revocation, session creation and invitation",
    );
  } catch (e) {
    await view.screenshot({ path: logs + "/share-viewer.png" });
    await approval.screenshot({ path: logs + "/share-review.png" });
    throw e;
  } finally {
    await view.close();
    await approval.close();
  }
}

export const localDM =
  (launcher, sid, b) =>
  (
    user,
    operation,
    payload,
    commandId = "channel:" + crypto.randomUUID(),
    expected = 200,
  ) => {
    const body = {
      context: {
        version: 1,
        permissionExpiresAt: Date.now() + 15000,
        sessionId: sid,
        user: user.id,
        commandId,
        source: {
          channel: user === b ? "dingtalk" : "feishu",
          channelId: "test",
          subject: "sender_" + user.id,
        },
      },
      operation,
      payload,
    };
    const output = execFileSync(
      launcher,
      [
        "exec",
        "-T",
        "agent-service",
        "sh",
        "-c",
        'curl -sS -w "%{http_code}" -H "X-Managed-Agents-Internal-Token: $MANAGED_AGENTS_INTERNAL_TOKEN" -H "Content-Type: application/json" --data-binary @- http://127.0.0.1:8084/internal/platform/sessions/channel',
      ],
      { input: JSON.stringify(body), encoding: "utf8" },
    );
    assert.equal(
      Number(output.slice(-3)),
      expected,
      operation + " " + output.slice(0, 175),
    );
    if (expected === 200) return JSON.parse(output.slice(0, -3));
  };
