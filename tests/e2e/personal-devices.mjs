// A real paired CLI and a separate browser, against only the native fixture stack.
import assert from "node:assert/strict";
import { mkdirSync, writeFileSync, readFileSync } from "node:fs";
import { spawn, execFileSync } from "node:child_process";
import { resolve } from "node:path";
import { once } from "node:events";
import { DeviceHandsClient } from "../../sdk/agent/typescript/dist/index.js";

export async function devices({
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
}) {
  const { agent } = cli("init", "Paired agent", "--model", "fixture");
  const root = resolve(home, "documents");
  mkdirSync(root);
  writeFileSync(resolve(root, "note.txt"), "paired-file-marker");
  const device = cli("device", "pair", "laptop", "--root", root);
  const id = device.id;
  assert.ok(id && !device.token);
  const key = JSON.parse(
    readFileSync(resolve(home, "managed", "devices", id + ".json"), "utf8"),
  );
  const limited = new DeviceHandsClient(url, key.token);
  assert.equal(
    (
      await fetch(url + "/api/user/devices", {
        headers: { Authorization: "Bearer " + key.token },
      })
    ).status,
    401,
  );
  assert.ok(!(await admin.devices()).some((d) => d.id === id));
  await assert.rejects(admin.revokeDevice(id), (e) =>
    [403, 404].includes(e.status),
  );
  const second = await c.pairDevice("tablet");
  const other = new DeviceHandsClient(url, second.token);
  const meta = async () => (await c.devices()).find((d) => d.id === id);
  const poll = (fn) =>
    expect.poll(fn, { timeout: 30000, intervals: [150, 300, 650] });
  const button = (name) => page.getByRole("button", { name, exact: true });
  let worker;
  const run = () => {
    worker = spawn(launcher, ["cli", "device", "run", id], {
      env,
      stdio: ["ignore", "ignore", "inherit"],
    });
  };
  const stop = async () => {
    if (worker && worker.exitCode === null && worker.signalCode === null) {
      const finished = once(worker, "exit");
      worker.kill();
      await finished;
    }
  };
  try {
    const plain = await c.createSession({
      agentId: agent.id,
      title: "cloud only",
    });
    const plainTurn = await plain.submit("device-probe");
    await poll(async () => (await plain.run(plainTurn.turnId)).status).toBe(
      "SUCCEEDED",
    );
    assert.ok(
      !(await plain.snapshot()).tools.some(
        (t) => t.name === "device_read_file",
      ),
    );
    const paired = cli("new", "CLI with device", "--device", id);
    assert.equal(paired.deviceId, id);
    const editor = execFileSync(launcher, ["acp"], {
      env: { ...env, AGENTRT_AGENT: agent.id, AGENTRT_DEVICE: id },
      encoding: "utf8",
      timeout: 20000,
      input: [
        {
          jsonrpc: "2.0",
          id: 1,
          method: "initialize",
          params: { protocolVersion: 1 },
        },
        {
          jsonrpc: "2.0",
          id: 2,
          method: "session/new",
          params: { cwd: root, mcpServers: [] },
        },
      ]
        .map((msg) => JSON.stringify(msg) + "\n")
        .join(""),
    });
    const created = editor
      .trim()
      .split("\n")
      .map((line) => JSON.parse(line))
      .find((msg) => msg.id === 2);
    assert.ok(created?.result?.sessionId, created?.error?.message);
    assert.equal(
      (await c.open(created.result.sessionId).snapshot()).deviceId,
      id,
    );
    console.log(
      "CLI and ACP created private sessions pinned to the paired device",
    );
    await page.reload();
    await page.getByLabel("工具执行位置", { exact: true }).selectOption(id);
    await page.getByLabel("会话标题").fill("Device handoff");
    await button("创建会话").click();
    await page.getByText("想从哪里开始？", { exact: true }).waitFor();
    const sid = new URL(page.url()).searchParams.get("session");
    const s = c.open(sid);
    assert.equal((await s.snapshot()).deviceId, id);
    const submit = async (input = "device-probe") => {
      const turn = cli("send", input, "--session", sid);
      await page
        .locator('[data-turn="' + turn.turnId + '"]')
        .getByRole("button", { name: "允许一次" })
        .waitFor();
      const active = await s.interactions(turn.turnId);
      assert.ok(
        active.some(
          (i) =>
            i.kind === "confirmation" && i.call?.name === "device_read_file",
        ),
      );
      return turn.turnId;
    };
    const done = async (key) =>
      poll(async () => (await s.run(key)).status).toBe("SUCCEEDED");
    const denied = await submit();
    await button("拒绝").click();
    await done(denied);
    assert.equal((await meta()).pending, 0);
    console.log(
      "Cloud-only session, owner isolation and denial before device dispatch verified",
    );
    const mixed = await submit("device-mixed-probe");
    await button("允许一次").click();
    await poll(async () => (await meta()).pending).toBe(1);
    await page
      .getByText(/等待设备上线/)
      .first()
      .waitFor();
    await page.screenshot({ path: logs + "/device-wait.png" });
    assert.equal(await other.claim(), undefined);
    if (process.env.AGENTRT_TEST_RESTART === "1") {
      const container = () =>
        execFileSync(launcher, ["ps", "-q", "agent-service"], {
          encoding: "utf8",
        }).trim();
      const previous = container();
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
      const current = container();
      assert.ok(
        current && current !== previous,
        "Agent Service was not replaced",
      );
      assert.equal((await meta()).pending, 1);
      console.log(
        "Agent Service replaced while the approved device read was offline",
      );
    }
    run();
    await done(mixed);
    const snapshot = await s.snapshot();
    const tools = snapshot.tools.filter((t) => t.turnId === mixed);
    assert.equal(
      tools.filter((t) => t.name === "memory" && t.status === "succeeded")
        .length,
      1,
    );
    assert.equal(
      tools.filter(
        (t) => t.name === "device_read_file" && t.status === "succeeded",
      ).length,
      1,
    );
    assert.equal(
      snapshot.turns.find((t) => t.turnId === mixed).output,
      "Device result received",
    );
    await page.getByText("Device result received", { exact: true }).waitFor();
    await stop();
    console.log(
      "One Turn used the platform memory tool and read the paired file after reconnecting",
    );
    const cancelled = await submit();
    await button("允许一次").click();
    await poll(async () => (await meta()).pending).toBe(1);
    const late = await limited.claim();
    assert.equal(late.path, "note.txt");
    await limited.renew(late);
    await s.cancel(cancelled);
    await poll(async () => (await meta()).pending).toBe(0);
    await assert.rejects(
      limited.finish(late, { content: "late" }),
      (e) => e.status === 409,
    );
    await poll(async () => (await s.run(cancelled)).status).toBe("CANCELLED");
    const revoked = await submit();
    await button("允许一次").click();
    await poll(async () => (await meta()).pending).toBe(1);
    cli("device", "revoke", id, "--yes");
    await assert.rejects(limited.claim(), (e) => e.status === 401);
    await poll(async () => (await s.run(revoked)).status).toMatch(
      /^(SUCCEEDED|FAILED)$/,
    );
    assert.ok(
      !(await s.snapshot()).tools.some(
        (t) => t.turnId === revoked && t.status === "succeeded",
      ),
    );
    await assert.rejects(
      c.createSession({ agentId: agent.id, deviceId: id }),
      (e) => [403, 404].includes(e.status),
    );
    console.log(
      "Cancellation fences late results and revocation closes both pending and new device requests",
    );
  } finally {
    await stop();
    await c.revokeDevice(id);
    await c.revokeDevice(second.id);
  }
}
