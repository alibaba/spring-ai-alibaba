// One real session, four entry points. No implicit endpoint or bearer inherited from the shell.
import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { createRequire } from "node:module";
import { createInterface } from "node:readline";
import { setTimeout as sleep } from "node:timers/promises";
import { AgentClient } from "../../sdk/agent/typescript/dist/index.js";

export async function checkClients({ mode, endpoint, agentId, token, dir }) {
  const env = {
    HOME: process.env.HOME,
    PATH: process.env.PATH,
    AGENTRT_HOME: dir + "/clients",
  };
  const cli = (args, input) =>
    JSON.parse(
      execFileSync(
        process.execPath,
        ["clients/cli/dist/index.js", ...args, "--json"],
        { input, env, encoding: "utf8", timeout: 25000 },
      ),
    );
  assert.deepEqual(cli(["connect", mode, "--url", endpoint]), {
    mode,
    endpoint,
  });
  cli(["login"], token + "\n");
  const { sessionId } = cli(["new", "Across clients", "--agent", agentId]);
  assert.ok(sessionId);
  const sdk = await AgentClient.connect({ mode, endpoint, token });
  const session = sdk.open(sessionId);
  const before = await session.snapshot();
  assert.equal(before.closed, false);
  const input = mode === "local" ? "build" : "local-probe";
  const requestId = crypto.randomUUID();
  const args = ["send", input, "--request", requestId, "--session", sessionId];
  const { turnId } = cli(args);
  assert.ok(turnId);
  assert.equal(cli(args).turnId, turnId);
  assert.equal((await session.receipt(requestId)).result?.turnId, turnId);
  const signal = AbortSignal.timeout(20000);
  let observed = false;
  for await (const u of session.watch({
    cursor: before.cursor,
    fromSnapshot: false,
    signal,
  })) {
    if (u.type === "committed" && u.event.turnId === turnId) {
      observed = true;
      break;
    }
  }
  assert.ok(observed);
  const recent = cli(["status", "--window", "1", "--session", sessionId]);
  assert.equal(recent.windowSize, 1);
  assert.equal(recent.turns[0].turnId, turnId);
  const { chromium } = createRequire(
    new URL(
      "../../cloud-agents/control-plane/console/package.json",
      import.meta.url,
    ),
  )("playwright");
  const browser = await chromium.launch({ headless: true });
  let output;
  try {
    const page = await browser.newPage();
    const failures = [];
    page.on("pageerror", (err) => failures.push(err.message));
    page.on("response", (r) => {
      if (r.status() >= 400)
        failures.push(new URL(r.url()).pathname + " " + r.status());
    });
    page.setDefaultTimeout(15000);
    await page.goto(
      endpoint + (mode === "local" ? "/" : "/chat.html") + "#" + sessionId,
    );
    await page.fill("#token", token);
    await page.click("#auth button");
    try {
      await page.locator("#heading", { hasText: "Across clients" }).waitFor();
    } catch (err) {
      console.error(
        "Chat",
        await page.locator("#heading").textContent(),
        await page.locator("#error").textContent(),
        failures,
      );
      throw err;
    }
    if (mode === "local") await page.getByText("批准", { exact: true }).click();
    for (let i = 0; i < 60; i++) {
      const { turns } = await session.snapshot();
      assert.equal(turns.length, 1);
      assert.equal(turns[0].turnId, turnId);
      if (turns[0].status === "succeeded") {
        output = turns[0].output;
        break;
      }
      assert.ok(!["failed", "canceled"].includes(turns[0].status));
      await sleep(250);
    }
    assert.ok(output);
    await page.locator("#out-" + turnId, { hasText: output }).waitFor();
  } finally {
    await browser.close();
  }
  if (process.env.AGENTRT_TEST_JAVA_CP) {
    execFileSync(
      "java",
      [
        "-cp",
        process.env.AGENTRT_TEST_JAVA_CP,
        "tests/runtime/SessionProbe.java",
        mode,
        sessionId,
        requestId,
        turnId,
      ],
      {
        env: {
          ...env,
          JAVA_HOME: process.env.JAVA_HOME,
          AGENTRT_URL: endpoint,
          AGENTRT_TOKEN: token,
          AGENTRT_TENANT: sdk.cloud?.space.tenant,
          AGENTRT_NAMESPACE: sdk.cloud?.space.name,
        },
        timeout: 25000,
      },
    );
    console.log(mode + " Java SDK recovered the CLI Turn and cursor");
  }
  const acp = spawn(process.execPath, ["clients/acp/dist/index.js"], {
    env,
    stdio: ["pipe", "pipe", "inherit"],
    timeout: 20000,
  });
  const reader = createInterface({ input: acp.stdout })[Symbol.asyncIterator]();
  const replay = [];
  async function call(id, method, params) {
    acp.stdin.write(
      JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n",
    );
    for (;;) {
      const line = await reader.next();
      assert.ok(!line.done, "ACP stopped");
      const response = JSON.parse(line.value);
      if (response.method === "session/update") replay.push(response.params);
      if (response.id === id) {
        assert.equal(response.error, undefined);
        return response.result;
      }
    }
  }
  try {
    assert.equal(
      (await call(1, "initialize", { protocolVersion: 1 })).protocolVersion,
      1,
    );
    await call(2, "session/load", {
      sessionId,
      cwd: process.cwd(),
      mcpServers: [],
    });
    for (const text of [input, output])
      assert.ok(
        replay.some(
          (r) => r.sessionId === sessionId && r.update.content?.text === text,
        ),
      );
  } finally {
    acp.kill();
  }
  console.log(
    mode +
      " CLI + Agent SDK + Web Chat + ACP verified one session and one Turn",
  );
}
