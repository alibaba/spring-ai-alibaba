import test from "node:test";
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import {
  readFile,
  writeFile,
  lstat,
  realpath,
  mkdtemp,
  rm,
} from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { openDatabase } from "../../runtime/storage/dist/index.js";
import { DurableRuntime } from "../../runtime/core/dist/index.js";
import { httpHost } from "../../runtime/server/dist/server.js";
import { AgentClient } from "../../sdk/agent/typescript/dist/index.js";
import { applyDeviceTool } from "../../sdk/agent/typescript/dist/session-device.js";
import { identity } from "../../sdk/adapter/typescript/dist/index.js";

async function host(t, harness) {
  const user = { tenant: "tenant", kind: "user", subject: "alice" };
  const rt = new DurableRuntime(await openDatabase(":memory:"), [
    {
      id: "main",
      harness,
      stateVersion: "1",
      version: "v1",
      instructions: "",
      tools: [],
    },
  ]);
  const worker = { ...user, kind: "worker", subject: "agent" };
  const token = randomUUID();
  const http = httpHost(rt, { tokens: { [token]: user } });
  await new Promise((resolve) => http.listen(0, "127.0.0.1", resolve));
  t.after(async () => {
    http.closeAllConnections();
    http.close();
    await rt.close();
  });
  const client = await AgentClient.connect({
    mode: "local",
    endpoint: "http://127.0.0.1:" + http.address().port,
    token,
  });
  const claim = async () =>
    (await rt.call(worker, "worker", "claim", { harness, stateVersion: "1" }))
      .work;
  const finish = async (text) => {
    const work = await claim();
    await rt.call(worker, "worker", "commit", {
      ...identity(work),
      kind: "complete",
      text,
      commitId: randomUUID(),
      checkpoint: { notPublic: "private" },
      appState: { secret: true },
    });
    return work;
  };
  return { rt, client, claim, finish };
}
test("reviewed transfer creates an idle, linked session on a different server without replaying source commands", async (t) => {
  const a = await host(t, "pi"),
    b = await host(t, "codex");
  const source = await a.client.createSession({ agentId: "main" });
  await source.submit("do not export");
  await assert.rejects(source.exportContext(), (e) => e.status === 409);
  await a.finish("skip this");
  const { turnId } = await source.submit("keep this");
  await a.finish("answer");
  const data = await source.exportContext({
    turnIds: [turnId],
    summary: "selected input",
    resources: [{ name: "notes.md", text: "approved" }],
  });
  assert.equal(data.context.history.length, 1);
  assert.ok(!/private|skip this|secret/.test(JSON.stringify(data)));
  const options = {
    agentId: "main",
    requestId: "reviewed",
    confirmedDigest: data.digest,
  };
  const tampered = structuredClone(data);
  tampered.context.history[0].input = "injected";
  await assert.rejects(b.client.importSession(tampered, options));
  assert.equal((await b.client.list()).items.length, 0);
  const dest = await b.client.importSession(data, options);
  assert.notEqual(dest.sessionId, source.sessionId);
  assert.equal((await dest.snapshot()).origin.sessionId, source.sessionId);
  assert.equal((await dest.snapshot()).turns.length, 0);
  assert.equal(await b.claim(), undefined);
  await dest.submit("continue");
  const work = await b.finish("done");
  assert.equal(work.definition.harness, "codex");
  assert.match(work.input, /keep this/);
  assert.match(work.input, /approved/);
  assert.ok(!work.input.includes("skip this"));
  assert.deepEqual(work.checkpoint, {});
  assert.equal(
    (await b.client.importSession(data, options)).sessionId,
    dest.sessionId,
  );
  assert.equal((await b.client.list()).items.length, 1);
  assert.equal((await source.snapshot()).turns.length, 2);
  await source.submit("Authorization: Bearer supersecret");
  await a.finish("skip");
  await assert.rejects(source.exportContext(), (e) => e.status === 400);
  const summary = await source.exportContext({
    turnIds: [],
    summary: "reviewed",
  });
  assert.equal(summary.context.history.length, 0);
  await assert.rejects(
    b.client.importSession(summary, {
      ...options,
      confirmedDigest: summary.digest,
    }),
    (e) => e.status === 409,
  );
});

test("device write recovery reuses evidence and never overwrites an existing or uncertain file", async (t) => {
  const tmp = await mkdtemp(join(tmpdir(), "paired-"));
  const before = process.env.AGENTRT_HOME;
  process.env.AGENTRT_HOME = tmp;
  t.after(async () => {
    if (before) process.env.AGENTRT_HOME = before;
    else delete process.env.AGENTRT_HOME;
    await rm(tmp, { recursive: true, force: true });
  });
  const root = await realpath(tmp);
  const { dev, ino } = await lstat(root);
  const folder = { root, dev, ino };
  const job = {
    action: "start",
    name: "write_file",
    executionId: "file",
    args: { path: "out.txt", content: "ZmlsZQ==" },
  };
  const run = (extra = {}, allow = true) =>
    applyDeviceTool(folder, "scope", { ...job, ...extra }, allow);
  assert.equal((await run({}, false)).status, "failed");
  const reply = await run();
  assert.equal(reply.status, "succeeded");
  assert.deepEqual(await run({ action: "recover" }), reply);
  await writeFile(join(root, "out.txt"), "edited");
  assert.deepEqual(await run({ action: "recover" }), reply);
  assert.equal((await run({ executionId: "other" })).status, "failed");
  assert.equal(
    (await run({ executionId: "no-proof", action: "recover" })).status,
    "unknown",
  );
  assert.equal(
    (
      await run({
        executionId: "traversal",
        args: { ...job.args, path: "../out.txt" },
      })
    ).status,
    "failed",
  );
  assert.equal(await readFile(join(root, "out.txt"), "utf8"), "edited");
});

test("portable session references and independent subscriber cursors only advance after delivery", async (t) => {
  const { client, finish } = await host(t, "pi");
  const session = await client.createSession({ agentId: "main" });
  const ref = JSON.parse(JSON.stringify(session.reference()));
  assert.deepEqual(Object.keys(ref).sort(), ["endpoint", "mode", "sessionId"]);
  const original = client.openReference(ref);
  assert.throws(
    () => client.openReference({ ...ref, endpoint: "http://localhost:9999" }),
    /original service/,
  );
  const other = await AgentClient.connect({
    mode: "local",
    endpoint: ref.endpoint,
    token: "another-credential",
  });
  assert.notEqual(
    await original.streamScope("web"),
    await other.openReference(ref).streamScope("web"),
  );
  assert.notEqual(
    await original.streamScope("web"),
    await original.streamScope("cli"),
  );
  const map = new Map();
  const storage = {
    load: async (scope) => map.get(scope),
    save: async (b) => map.set(b.scope, b),
  };
  async function next(deliver) {
    const ctrl = new AbortController();
    await original.follow(
      "web",
      storage,
      async (update) => {
        deliver(update);
        ctrl.abort();
      },
      { signal: AbortSignal.any([ctrl.signal, AbortSignal.timeout(5000)]) },
    );
    assert.equal(ctrl.signal.aborted, true);
  }
  await next((update) => assert.equal(update.type, "snapshot"));
  const seen = map.values().next().value;
  await session.submit("hello");
  await finish("response");
  let first;
  await assert.rejects(
    next((update) => {
      first = update;
      throw Error("consumer interruption");
    }),
    /consumer interruption/,
  );
  assert.deepEqual(map.get(seen.scope), seen);
  await next((update) => {
    assert.equal(update.type, "committed");
    assert.deepEqual(update, first);
  });
  assert.ok(BigInt(map.get(seen.scope).sequence) > BigInt(seen.sequence));
  assert.equal(map.size, 1);
});
