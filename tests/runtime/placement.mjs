import { strict as assert } from "node:assert";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { mkdirSync, readFileSync, writeFileSync, statSync } from "node:fs";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";

export async function verifyPlacement({
  dir,
  env,
  client,
  url,
  token,
  agentId,
  modelEndpoint,
  waitFor,
  cliPath = process.env.AGENTRT_TEST_DEVICE_CLI ?? "clients/cli/dist/index.js",
}) {
  const root = join(dir, "device-workspace"),
    home = join(dir, "device-state");
  mkdirSync(root, { mode: 0o700 });
  writeFileSync(join(root, "transfer.txt"), "device-test");
  const childEnv = {
    ...env,
    AGENTRT_URL: url,
    AGENTRT_HOME: home,
    AGENTRT_TOKEN: token,
    AGENTRT_AGENT: agentId,
    AGENTRT_MODE: "cloud",
  };
  const cli = (...args) =>
    JSON.parse(
      execFileSync(
        process.execPath,
        [cliPath, "--json", ...args],
        { env: childEnv, encoding: "utf8", timeout: 30000 },
      ),
    );
  const pair = cli("device", "pair", "laptop", "--root", root);
  const session = await client.createSession({ agentId });
  const sid = session.sessionId;
  let device;
  // Terminate the isolated client *after* committing its local receipt but
  // before the observation crosses the wire. The next process must reconcile.
  const crashHook = join(dir, "lost-observation.mjs");
  writeFileSync(
    crashHook,
    [
      "const send = globalThis.fetch;",
      "globalThis.fetch = async (url, init) => {",
      "  if (String(url).endsWith('/device') && init?.body) {",
      "    const body = JSON.parse(init.body);",
      "    if(body.method==='observe' && body.result?.path==='local.txt') process.exit(76);",
      "  }",
      "  return send(url,init);",
      "};",
    ].join("\n"),
  );
  const start = (dropReceipt = false) => {
    device = spawn(
      process.execPath,
      [
        ...(dropReceipt ? ["--import", crashHook] : []),
        cliPath,
        "device",
        "run",
        pair.id,
        "--session",
        sid,
        "--inference",
        "--allow-write",
      ],
      {
        env: {
          PATH: env.PATH,
          HOME: env.HOME,
          AGENTRT_MODE: "cloud",
          AGENTRT_HOME: home,
          OPENAI_BASE_URL: modelEndpoint,
          OPENAI_API_KEY: "device-fixture",
        },
        stdio: ["ignore", "ignore", "inherit"],
      },
    );
  };
  const stop = async () => {
    if (device && device.exitCode === null && device.signalCode === null) {
      const exited = once(device, "exit");
      device.kill();
      await exited;
    }
  };
  const until = async (fn, label) => {
    for (let i = 0; i < 60; i++) {
      const value = await fn();
      if (value) return value;
      await delay(350);
    }
    assert.fail(label);
  };
  try {
    const capabilities = await session.placement();
    assert.equal(capabilities.portable, true, JSON.stringify(capabilities));
    assert.ok(
      capabilities.availableTools.includes("read_file"),
      "sandbox must expose its portable read tool",
    );
    assert.ok(capabilities.availableTools.includes("write_file"));
    start();
    await until(
      async () =>
        (await session.placement()).devices.find(
          (d) => d.deviceId === pair.id && d.inference,
        ),
      "paired device missing",
    );
    const change = async (harness, tools) => {
      const view = await session.placement();
      const binding = await session.configurePlacement(view, {
        harnessDevice: harness,
        tools,
      });
      assert.equal(binding.revision, view.revision + 1);
      assert.equal(
        cli("placement", "--session", sid).revision,
        binding.revision,
      );
      return binding;
    };
    const step = async (binding, input, expected, interrupt = false) => {
      const { turnId } = await session.submit(input, {
        expectedPlacementRevision: binding.revision,
      });
      const approval = await until(async () => {
        const current = await session.snapshot();
        const turn = current.turns.find((t) => t.turnId === turnId);
        assert.notEqual(turn?.status, "FAILED", JSON.stringify(turn));
        return current.interactions.find((i) => i.turnId === turnId);
      }, "missing file approval for " + input);
      assert.equal(
        approval.name,
        input === "placement-read" ? "read_file" : "write_file",
      );
      if (interrupt) await stop();
      await assert.rejects(
        session.configurePlacement(await session.placement(), {
          harnessDevice: null,
        }),
        (e) => e.status === 409,
      );
      await session.approve(turnId, approval.interactionId, true);
      if (interrupt) {
        await delay(1200);
        assert.equal((await session.run(turnId)).status, "WAITING");
        start();
      }
      let original;
      if (input === "placement-write") {
        await until(
          () => device.exitCode !== null,
          "expected lost observation",
        );
        assert.equal(device.exitCode, 76);
        original = statSync(join(root, "local.txt"));
        assert.equal((await session.run(turnId)).status, "WAITING");
        start();
      }
      await waitFor(turnId, "SUCCEEDED", session);
      if (original) {
        const current = statSync(join(root, "local.txt"));
        assert.equal(current.ino, original.ino);
        assert.equal(current.mtimeMs, original.mtimeMs);
      }
      const run = await session.run(turnId);
      const tool = (await session.snapshot()).tools.find(
        (t) => t.turnId === turnId,
      );
      assert.equal(
        tool?.status,
        "succeeded",
        JSON.stringify({ tool, output: run.output }),
      );
      assert.match(JSON.stringify(run.output), expected);
    };
    const first = await change(null, {
      read_file: pair.id,
      write_file: pair.id,
    });
    await step(first, "placement-read", /ZGV2aWNlLXRlc3Q=/, true);
    await stop();
    start(true);
    await step(first, "placement-write", /local\.txt/);
    assert.equal(readFileSync(join(root, "local.txt"), "utf8"), "local");
    const second = await change(pair.id, {});
    await step(second, "placement-read", /ZGV2aWNlLXRlc3Q=/);
    const third = await change(pair.id, { read_file: null, write_file: null });
    await step(third, "placement-cloud-write", /Result:/);
    await step(third, "placement-read", /Y2xvdWQtdGVzdA==/);
    const final = await change(null, {});
    await step(final, "placement-read", /Y2xvdWQtdGVzdA==/);
    const last = await session.submit("local-probe", {
      expectedPlacementRevision: final.revision,
    });
    await waitFor(last.turnId, "SUCCEEDED", session);
    if (process.env.AGENTRT_TEST_TRANSFER === "true") {
      const { verifyTransfer } = await import("./transfer.mjs");
      await verifyTransfer({
        dir,
        url,
        token,
        agentId,
        sessionId: sid,
        turnId: last.turnId,
        waitFor,
      });
    }
    await client.revokeDevice(pair.id);
    await until(
      () => device.exitCode !== null,
      "revocation should stop device polling",
    );
    console.log(
      "Pi placement verified across four combinations, approved restart, lost receipt reconciliation and revocation",
    );
  } finally {
    await stop();
    await client.revokeDevice(pair.id).catch(() => {});
  }
}
