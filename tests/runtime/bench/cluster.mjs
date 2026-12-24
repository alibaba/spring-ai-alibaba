// Run inside an isolated acceptance namespace with the disposable provider from tests/e2e/fixture.mjs.
import assert from "node:assert/strict";
import { readFileSync, writeFileSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { setTimeout as sleep } from "node:timers/promises";
import { AgentClient } from "../../../sdk/agent/runtime-ts/dist/index.js";

const [phase, dir] = process.argv.slice(2);
const [user, guest] = JSON.parse(readFileSync(dir + "/clients.json", "utf8"));
const api = process.env.AGENTRT_URL || "http://api:8100";
const fixtureUrl = process.env.AGENTRT_TEST_FIXTURE_URL || "http://fixture:9401";
const client = new AgentClient(api, user);
const record = dir + "/scenario.json";
async function fixture(body) {
  const resp = await fetch(
    fixtureUrl + (body ? "/config" : "/stats"),
    body ? { method: "POST", body: JSON.stringify(body) } : undefined,
  );
  assert.ok(resp.ok);
  return resp.json();
}
async function until(read, timeout = 30000, delay = 90) {
  const deadline = performance.now() + timeout;
  do {
    const result = await read();
    if (result) return result;
    await sleep(delay);
  } while (performance.now() < deadline);
  throw Error("timeout " + phase);
}
async function finish(s, id, timeout = 30000) {
  return until(async () => {
    const turn = await s.turn(id);
    if (["failed", "canceled"].includes(turn.status))
      throw Error("turn " + id + " " + turn.status + " " + turn.reason);
    return turn.status === "succeeded" && turn;
  }, timeout);
}
async function begin() {
  const previous = await fixture();
  await fixture({ hold: true, dropReceipt: true, calls: ["build"] });
  const s = await client.createSession({ agentId: "review" });
  const requestId = randomUUID();
  const { turnId, cursor } = await s.submit("Build", { requestId });
  const pending = await until(async () => (await s.snapshot()).interactions[0]);
  const outsider = new AgentClient(api, guest).open(s.sessionId);
  await assert.rejects(outsider.snapshot(), { code: "NOT_FOUND" });
  await s.approve(turnId, pending.interactionId, true);
  const job = await until(
    async () => (await fixture()).jobs[previous.jobs.length],
  );
  assert.equal(job.status, "running");
  const saved = {
    turnId,
    cursor,
    sessionId: s.sessionId,
    requestId,
    executionId: job.executionId,
    prompts: previous.prompts.length,
  };
  writeFileSync(record, JSON.stringify(saved), { mode: 0o600 });
  console.log(
    JSON.stringify({
      turnId,
      executionId: job.executionId,
      state: "tool-running",
      otherTenantDenied: true,
    }),
  );
}
async function resume() {
  const { turnId, sessionId, cursor, requestId, executionId, prompts } =
    JSON.parse(readFileSync(record));
  const s = client.open(sessionId);
  assert.equal((await s.receipt(requestId)).result.turnId, turnId);
  assert.equal((await s.submit("Build", { requestId })).turnId, turnId);
  const t = await finish(s, turnId, 150000);
  assert.equal(t.tools[0].executionId, executionId);
  const stats = await fixture();
  assert.equal(stats.prompts.length - prompts, 2);
  assert.equal(stats.attempts[executionId], 1);
  assert.equal(
    stats.jobs.filter(
      (j) => j.executionId === executionId && j.status === "succeeded",
    ).length,
    1,
  );
  assert.equal(
    stats.prompts.at(-1).messages.filter((m) => m.role === "tool").length,
    1,
  );
  assert.equal(
    (await s.graph(turnId)).steps.filter((step) => step.kind === "apply")
      .length,
    1,
  );
  const records = (await s.events({ cursor })).events;
  assert.ok(records.length > 0);
  assert.equal(new Set(records.map((e) => e.seq)).size, records.length);
  console.log(
    JSON.stringify({
      turnId,
      executionId,
      state: t.status,
      modelRequests: 2,
      toolSubmissions: 1,
      applications: 1,
      events: records.length,
      finishedAt: Date.now(),
    }),
  );
}
async function load() {
  const concurrency = 4,
    duration = 60000,
    stats = await fixture();
  const receipts = [],
    endToEnd = [],
    unique = new Set();
  await fixture({ hold: false, dropReceipt: false, calls: [] });
  const sessions = await Promise.all(
    Array.from({ length: concurrency }, () =>
      client.createSession({ agentId: "simple" }),
    ),
  );
  const start = performance.now();
  await Promise.all(
    sessions.map(async (session) => {
      while (performance.now() - start < duration) {
        const before = performance.now(),
          requestId = randomUUID();
        const receipt = await session.submit("One short answer", { requestId });
        receipts.push(performance.now() - before);
        assert.ok(!unique.has(receipt.turnId));
        unique.add(receipt.turnId);
        assert.equal(
          (await session.submit("One short answer", { requestId })).turnId,
          receipt.turnId,
        );
        const result = await finish(session, receipt.turnId);
        assert.equal(result.modelCalls, 1);
        endToEnd.push(performance.now() - before);
      }
    }),
  );
  const elapsedMs = Math.round(performance.now() - start);
  const after = await fixture();
  assert.equal(after.prompts.length - stats.prompts.length, unique.size);
  assert.equal(after.jobs.length, stats.jobs.length);
  const p95 = (values) =>
    +values
      .sort((a, b) => a - b)
      [Math.ceil(values.length * 0.95) - 1].toFixed(2);
  const result = {
    elapsedMs,
    concurrency,
    turns: unique.size,
    modelRequests: after.prompts.length - stats.prompts.length,
    completed: endToEnd.length,
    admissionP95ms: p95(receipts),
    endToEndP95ms: p95(endToEnd),
  };
  console.log(JSON.stringify(result));
  assert.equal(result.completed, result.turns);
  assert.ok(result.admissionP95ms < 500);
  assert.ok(result.endToEndP95ms < 10000);
}
switch (phase) {
  case "status": {
    const { turnId, sessionId, requestId, executionId } = JSON.parse(
      readFileSync(record),
    );
    const s = client.open(sessionId);
    const t = await s.turn(turnId);
    assert.equal((await s.receipt(requestId)).result.turnId, turnId);
    assert.equal(t.status, "succeeded");
    assert.equal(t.tools[0].executionId, executionId);
    console.log(
      JSON.stringify({ turnId, state: t.status, receiptMatched: true }),
    );
    break;
  }
  case "before": {
    const s = await client.createSession({ agentId: "simple" });
    const requestId = randomUUID();
    writeFileSync(
      dir + "/outage.json",
      JSON.stringify({
        requestId,
        sessionId: s.sessionId,
        prompts: (await fixture()).prompts.length,
      }),
      { mode: 0o600 },
    );
    console.log(JSON.stringify({ requestId }));
    break;
  }
  case "offline":
  case "after": {
    const { requestId, sessionId, prompts } = JSON.parse(
      readFileSync(dir + "/outage.json"),
    );
    const s = client.open(sessionId);
    const input = "verify storage " + requestId;
    const submit = () => s.submit(input, { requestId });
    if (phase === "offline") {
      const err = await submit().then(
        () => null,
        (e) => e,
      );
      assert.ok(err?.status >= 500);
      console.log(JSON.stringify({ requestId, unavailable: err.status }));
      break;
    }
    assert.equal((await s.receipt(requestId)).found, false);
    // A tool scenario can span the same outage. Reset the provider only
    // after that Turn has resumed, and count this request's prompts alone.
    await fixture({ hold: false, dropReceipt: false, calls: [] });
    const first = await submit();
    assert.equal((await submit()).turnId, first.turnId);
    const turn = await finish(s, first.turnId);
    const calls = (await fixture()).prompts
      .slice(prompts)
      .filter((p) =>
        p.messages.some((m) => m.role === "user" && m.content === input),
      );
    assert.equal(calls.length, 1);
    assert.equal(turn.modelCalls, 1);
    assert.equal((await s.runs()).items.length, 1);
    console.log(
      JSON.stringify({
        requestId,
        state: turn.status,
        turnId: first.turnId,
        modelRequests: calls.length,
      }),
    );
    break;
  }
  case "begin":
    await begin();
    break;
  case "release":
    await fixture({ hold: false });
    break;
  case "resume":
    await resume();
    break;
  case "load":
    await load();
    break;
  default:
    throw Error("unknown phase");
}
