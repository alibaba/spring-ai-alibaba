import { test } from "node:test";
import { execFileSync } from "node:child_process";
import { createServer } from "node:http";
import { once } from "node:events";
import { randomUUID } from "node:crypto";
import { resolve } from "node:path";
import assert from "node:assert/strict";
import { mcp, sandbox } from "../../../workers/hands/dist/plugins.js";
import { suite, pg, until, agent, completed } from "./lab.mjs";
const operation = () => ({
  job: {
    executionId: randomUUID(),
    action: "start",
    args: { project: "demo" },
    binding: { schema: { type: "object" } },
  },
  signal: AbortSignal.timeout(16000),
});
test("MCP handshake, discovery, schema check and recovery by execution identity", async (t) => {
  const trace = [];
  const server = createServer(async (req, res) => {
    if (req.method !== "POST") {
      res.writeHead(405);
      res.end();
      return;
    }
    let raw = "";
    for await (const buf of req) raw += buf;
    const { id, method, params } = JSON.parse(raw);
    if (id === undefined) {
      res.writeHead(202);
      res.end();
      return;
    }
    const output = (result) => {
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ jsonrpc: "2.0", id, result }));
    };
    if (method === "initialize")
      return output({
        protocolVersion: params.protocolVersion,
        serverInfo: { name: "jobs", version: "1" },
        capabilities: { tools: {} },
      });
    if (method === "tools/list")
      return output({
        tools: ["start", "status"].map((name) => ({
          name,
          inputSchema: { type: "object" },
        })),
      });
    if (method === "tools/call") {
      trace.push(params);
      return output({
        content: [],
        structuredContent: {
          status: params.name === "start" ? "running" : "succeeded",
          executionId: params._meta["agentrt/executionId"],
          handle: "job-9",
          result: "ok",
        },
      });
    }
    res.writeHead(404);
    res.end();
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  t.after(() => {
    server.closeAllConnections();
    server.close();
  });
  const tool = mcp({
    url: "http://127.0.0.1:" + server.address().port,
    start: "start",
    query: "status",
  });
  const op = operation();
  assert.equal((await tool.run(op)).status, "running");
  op.job.handle = "job-9";
  assert.equal((await tool.recover(op)).status, "succeeded");
  assert.equal(trace[1].arguments.executionId, op.job.executionId);
  op.job.binding.schema.properties = { extra: { type: "string" } };
  assert.equal((await tool.run(op)).status, "failed");
  assert.equal(trace.length, 2);
  const def = agent("remote-mcp", "typescript");
  def.tools[0].target = "builder";
  def.tools[0].schema = { type: "object" };
  const s = await suite(t, {
    extra: [def],
    mcp: {
      target: "builder",
      url: "http://127.0.0.1:" + server.address().port,
      mcp: { build: { start: "start", query: "status" } },
    },
  });
  const session = await s.user().createSession({ agentId: "remote-mcp" });
  s.worker("typescript");
  const { turnId } = await session.submit("use direct connector");
  const result = await completed(session, turnId);
  assert.equal(result.tools[0].result, "ok");
  assert.equal(trace.at(-1).arguments.executionId, result.tools[0].executionId);
  assert.equal(trace.length, 4);
});

test("isolated Docker job can be observed after executor replacement", async (t) => {
  const image = execFileSync(
    "docker",
    [
      "image",
      "inspect",
      "--format",
      "{{index .RepoDigests 0}}",
      "postgres:17-alpine",
    ],
    { encoding: "utf8" },
  ).trim();
  const tool = () =>
    sandbox(resolve("examples/runtime"), image, [
      "sh",
      "-c",
      "sleep 1; test -r hands.json && echo WORKSPACE_OK",
    ]);
  const op = operation();
  t.after(() => {
    try {
      execFileSync("docker", ["rm", "-f", "agentrt-" + op.job.executionId], {
        stdio: "ignore",
      });
    } catch {}
  });
  const job = await tool().run(op);
  assert.equal(job.status, "running");
  const result = await until(async () => {
    const value = await tool().recover(op);
    return value.status !== "running" && value;
  });
  assert.equal(result.status, "succeeded", JSON.stringify(result));
  assert.match(result.result.output, /WORKSPACE_OK/);
});

test("PG Node API receives encrypted previews from coordinator, relay outbox contains only hints", async (t) => {
  const s = await suite(t, {
    database: await pg(t),
    split: true,
    outbox: true,
  });
  const session = await s.user().createSession({ agentId: "ts" });
  const stream = session.watch({
    signal: AbortSignal.timeout(12000),
    fromSnapshot: true,
    preview: true,
  });
  await stream.next();
  const seen = (async () => {
    for await (const entry of stream)
      if (entry.type === "preview") return entry.preview;
  })();
  const { turnId } = await session.submit("do-not-publish-this");
  const { items } = await s.rpc("relay", "admin", "poll", {});
  assert.equal(items[0].hint.turnId, turnId);
  assert.ok(!JSON.stringify(items).includes("do-not-publish-this"));
  const ack = { receipt: items[0].receipt, messageId: items[0].hint.messageId };
  assert.equal((await s.rpc("relay", "admin", "ack", ack)).removed, true);
  assert.equal((await s.rpc("relay", "admin", "ack", ack)).removed, false);
  const { work } = await s.rpc("typescript", "worker", "claim", {
    harness: "typescript",
    stateVersion: "1",
  });
  const model = await s.rpc("typescript", "worker", "commit", {
    ...work,
    kind: "prepare",
    commitId: randomUUID(),
  });
  await s.rpc("typescript", "worker", "preview", {
    ...model.work,
    text: "working",
  });
  const hint = await seen;
  assert.equal(hint.turnId, turnId);
  assert.equal(hint.text, "working");
  await session.cancel(turnId);
});

test("split deployment commits history with Session API offline and restores a single checkpoint head", async (t) => {
  const s = await suite(t, {
    database: await pg(t),
    split: true,
    lease: 25000,
  });
  const original = await s.user().createSession({ agentId: "ts" });
  const { turnId } = await original.submit("remember");
  await s.stop(s.server.proc);
  const claim = async () =>
    (
      await s.rpc("typescript", "worker", "claim", {
        harness: "typescript",
        stateVersion: "1",
      })
    ).work;
  const commit = (w, kind, d) =>
    s.rpc("typescript", "worker", "commit", {
      ...w,
      kind,
      ...d,
      commitId: randomUUID(),
    });
  const work = await claim();
  assert.equal(work.turnId, turnId);
  const prepared = await commit(work, "prepare", {
    checkpoint: { private: "input" },
  });
  await commit(prepared.work, "decision", {
    checkpoint: { private: "harness" },
    appState: { revision: 17 },
    decision: { text: "saved", calls: [] },
  });
  const replacement = await s.node("session");
  const session = s.user("alice", replacement.url).open(original.sessionId);
  assert.deepEqual(
    (await session.history()).items.map((m) => m.text),
    ["remember", "saved"],
  );
  const { headPosition } = await session.checkpoints();
  assert.ok(headPosition > 0);
  const peer = await s.node("session");
  const other = s.user("alice", peer.url).open(original.sessionId);
  const results = await Promise.allSettled([
    session.restore(headPosition, headPosition),
    other.restore(headPosition, headPosition),
  ]);
  assert.equal(results.filter((r) => r.status === "fulfilled").length, 1);
  assert.equal(results.find((r) => r.status === "rejected").reason.status, 409);
  const points = await session.checkpoints();
  assert.equal(points.items.length, 2);
  await session.submit("continue");
  const next = await claim();
  assert.deepEqual({ ...next.appState }, { revision: 17 });
  assert.deepEqual({ ...next.checkpoint }, { private: "harness" });
  assert.ok(next.epoch > work.epoch);
  assert.equal(
    (await session.events()).events.filter((e) => e.type === "thread.restored")
      .length,
    1,
  );
});
