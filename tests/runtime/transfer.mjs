import assert from "node:assert/strict";
import { execFileSync, spawn } from "node:child_process";
import { once } from "node:events";
import { mkdirSync, statSync } from "node:fs";
import { createServer } from "node:http";
import { join } from "node:path";
import { address, completed, port, until } from "./e2e/lab.mjs";
import { respond } from "./e2e/responses.mjs";
import { AgentClient } from "../../sdk/agent/typescript/dist/index.js";

// An existing cloud Turn remains on Pi. Only a reviewed slice of its
// conversation crosses the boundary into a fresh native Codex Thread.
export async function verifyTransfer({
  dir,
  url,
  token,
  agentId,
  sessionId,
  turnId,
  waitFor,
}) {
  const root = join(dir, "import-home");
  mkdirSync(root, { mode: 0o700 });
  const env = { PATH: process.env.PATH, HOME: root, AGENTRT_HOME: root };
  const key = crypto.randomUUID(),
    worker = crypto.randomUUID();
  const local = await port();
  const defaultAgent = {
    id: "default",
    harness: "codex",
    version: "1",
    stateVersion: "1",
    instructions: "Read context",
    tools: [],
  };
  const config = {
    tokens: {
      [key]: { tenant: "local", kind: "user", subject: "owner" },
      [worker]: {
        tenant: "local",
        kind: "worker",
        subject: "codex",
        harnesses: ["codex"],
      },
    },
    agents: [defaultAgent],
  };
  const requests = [];
  const marker = "returned-" + crypto.randomUUID();
  const model = createServer(async (req, res) => {
    let s = "";
    for await (const chunk of req) s += chunk;
    const request = JSON.parse(s);
    requests.push(request);
    respond(res, request, true, undefined, undefined, marker);
  }).listen(0, "127.0.0.1");
  await once(model, "listening");
  const cli = "clients/cli/dist/index.js";
  const host = spawn(process.execPath, [cli, "server", "--harness", "codex"], {
    env: {
      ...env,
      AGENTRT_CONFIG_JSON: JSON.stringify(config),
      AGENTRT_APP_HOME: root,
      AGENTRT_LOCAL_PORT: String(local),
      AGENTRT_WORKER_TOKEN: worker,
      AGENTRT_MODEL: "gpt-5.4",
      OPENAI_BASE_URL: address(model.address().port) + "/v1",
      OPENAI_API_KEY: "fake-local",
      AGENTRT_CODEX_BIN: process.env.AGENTRT_CODEX_BIN ?? "codex",
    },
    stdio: ["ignore", "pipe", "pipe"],
  });
  let ready = false;
  for (const stream of [host.stdout, host.stderr])
    stream.on("data", (buf) => {
      if (String(buf).includes("Runtime http")) ready = true;
    });
  const transfer = (mode, ...args) =>
    JSON.parse(
      execFileSync(
        process.execPath,
        [
          cli,
          "transfer",
          ...args,
          "--mode",
          mode,
          "--url",
          mode === "local" ? address(local) : url,
        ],
        {
          env: { ...env, AGENTRT_TOKEN: mode === "local" ? key : token },
          encoding: "utf8",
          timeout: 30000,
        },
      ),
    );
  const review = (mode, sid, turn, file) => {
    const where = join(root, file);
    transfer(mode, "export", sid, "--turn", turn, "--out", where);
    assert.equal(statSync(where).mode & 0o777, 0o600);
    const preview = transfer(mode, "inspect", where);
    assert.equal(preview.context.history.length, 1);
    assert.equal(preview.context.source.service, mode);
    assert.equal(preview.context.source.sessionId, sid);
    assert.equal(preview.context.history[0].turnId, turn);
    const other = mode === "local" ? "cloud" : "local";
    const args = [
      "import",
      where,
      "--agent",
      other === "local" ? "default" : agentId,
      "--request",
      crypto.randomUUID(),
      "--confirm",
      preview.digest,
    ];
    const result = transfer(other, ...args);
    assert.equal(transfer(other, ...args).sessionId, result.sessionId);
    return { preview, id: result.sessionId };
  };
  try {
    await until(() => ready);
    const toLocal = review("cloud", sessionId, turnId, "to-local.json");
    const localClient = await AgentClient.connect({
      mode: "local",
      endpoint: address(local),
      token: key,
    });
    const target = localClient.open(toLocal.id);
    assert.equal((await target.snapshot()).turns.length, 0);
    assert.equal(requests.length, 0);
    const next = await target.submit("continue in Codex");
    const done = await completed(target.transport, next.turnId);
    assert.equal(done.output, marker, done.status);
    assert.ok(
      JSON.stringify(requests[0].input).includes(
        toLocal.preview.context.history[0].output,
      ),
    );
    const back = review(
      "local",
      target.sessionId,
      next.turnId,
      "to-cloud.json",
    );
    const cloud = await AgentClient.connect({
      mode: "cloud",
      endpoint: url,
      token,
    });
    const restored = cloud.open(back.id);
    const snap = await restored.snapshot();
    assert.equal(snap.turns.length, 0);
    assert.equal(snap.origin.sessionId, toLocal.id);
    assert.equal(snap.origin.harness, "codex");
    const final = await restored.submit("local-probe");
    await waitFor(final.turnId, "SUCCEEDED", restored.cloud);
    assert.equal(
      (await cloud.open(sessionId).snapshot()).turns.at(-1).turnId,
      turnId,
    );
    console.log(
      "Reviewed Cloud Pi → local Codex → Cloud Pi transfer, no action replay and idempotent import verified",
    );
  } finally {
    if (host.exitCode === null && host.signalCode === null) {
      const exit = once(host, "exit");
      host.kill();
      await exit;
    }
    model.closeAllConnections();
    model.close();
  }
}
