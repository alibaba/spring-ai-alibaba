import { test } from "node:test";
import assert from "node:assert/strict";
import { mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { randomUUID } from "node:crypto";
import { openDatabase } from "../../runtime/storage/dist/index.js";
import { adapter as typescriptAdapter } from "../../harnesses/typescript/dist/index.js";
import {
  AgentWorker,
  defineAgent,
  defineProgram,
  codeMode,
} from "../../sdk/adapter/typescript/dist/index.js";
import { applyStateChange } from "../../runtime/protocol/dist/index.js";
import { DurableRuntime } from "../../runtime/core/dist/index.js";

const definition = {
  id: "default",
  stateVersion: "1",
  version: "v1",
  instructions: "",
  tools: [],
  harness: "probe",
};
const principal = (kind, subject = kind, tenant = "team") => ({
  kind,
  tenant,
  subject,
});
const actor = principal("user");
async function setup(t, tools = [], settings = {}) {
  const { file = ":memory:", dispatch, ...config } = settings;
  let db = await openDatabase(file);
  let skew = 0;
  const runtime = () =>
    new DurableRuntime(
      {
        transact: (fn) =>
          db.transact((tx) => fn({ ...tx, now: tx.now + skew })),
        close: () => db.close(),
      },
      [{ ...definition, tools, ...config }],
      1100,
      false,
      undefined,
      dispatch,
    );
  let rt = runtime();
  t.after(() => rt.close());
  const sid = "s",
    session = (op, data = {}) =>
      rt.call(actor, "session", op, { sessionId: sid, ...data });
  const claim = async (name = "agent") =>
    (
      await rt.call(principal("worker", name), "worker", "claim", {
        harness: "probe",
        stateVersion: "1",
      })
    ).work;
  const submit = async (input, threadId = "main", requestId = randomUUID()) =>
    (await session("submit", { requestId, input, threadId })).turnId;
  const commit = (work, data, name = "agent", commitId = randomUUID()) =>
    rt.call(principal("worker", name), "worker", "commit", {
      ...work,
      ...data,
      commitId,
    });
  const execute = (op, d = {}) =>
    rt.call(
      { ...principal("hands", "device"), target: "desk" },
      "execution",
      op,
      d,
    );
  const control = (turnId, action, d = {}) =>
    session("control", { turnId, action, requestId: randomUUID(), ...d });
  await session("create");
  return {
    rt,
    session,
    claim,
    submit,
    commit,
    execute,
    control,
    now: () => Date.now() + skew,
    db,
    restart: async (overrides = {}) => {
      await rt.close();
      Object.assign(config, overrides);
      db = await openDatabase(file);
      rt = runtime();
      return rt;
    },
    advance: () => (skew += 2000),
  };
}
test("convert a queued Turn to a steering message atomically and only once", async (t) => {
  const { session, claim, submit, control, advance } = await setup(t);
  const active = await submit("first");
  await claim();
  const source = await submit("additional context");
  const data = {
    sourceTurnId: source,
    expectedInputRevision: 1,
    requestId: "merge",
  };
  await assert.rejects(
    control(active, "steer", { ...data, expectedInputRevision: 2 }),
    { code: "CONFLICT" },
  );
  const receipt = await control(active, "steer", data);
  assert.deepEqual(await control(active, "steer", data), receipt);
  const merged = (await session("snapshot", { includeMessages: true }))
    .pendingInputs;
  assert.equal(merged.length, 1);
  assert.equal(merged[0].sourceTurnId, source);
  assert.equal(merged[0].input, "additional context");
  assert.equal((await session("turn", { turnId: source })).status, "canceled");
  await assert.rejects(
    control(active, "steer", { ...data, requestId: "twice" }),
    { code: "CONFLICT" },
  );
  advance();
  const next = await claim("new");
  assert.equal(next.turnId, active);
  assert.deepEqual(
    next.controls.map((x) => x.input),
    ["additional context"],
  );
  await control(active, "cancel");
  assert.equal(await claim(), undefined);
});

test("request scope, session FIFO, pause, expiry, stale writes and cursor reset", async (t) => {
  const { rt, session, claim, submit, commit, advance, control } =
    await setup(t);
  await session("openThread", { threadId: "parallel", requestId: "thread" });
  const a = await submit("first", "main", "r");
  const b = await submit("second");
  const c = await submit("parallel", "parallel", "r");
  assert.equal(await submit("first", "main", "r"), a);
  await assert.rejects(control(a, "cancel", { requestId: "r" }), {
    code: "CONFLICT",
  });
  const old = await claim();
  assert.equal(old.turnId, a);
  const other = await claim("other");
  assert.equal(other.turnId, c);
  assert.equal(await claim(), undefined);
  await control(c, "cancel", { threadId: "parallel" });
  advance();
  const next = await claim("new");
  assert.equal(next.turnId, a);
  await assert.rejects(commit(old, { kind: "fail", reason: "late" }), {
    code: "FENCED",
  });
  await control(a, "pause");
  assert.equal(await claim(), undefined);
  await control(a, "resume");
  const resumed = await claim();
  assert.ok(resumed.epoch > next.epoch);
  const snap = await session("snapshot");
  await control(a, "cancel");
  assert.equal((await claim()).turnId, b);
  const page = await session("events", { cursor: snap.cursor });
  assert.ok(page.events.some((e) => e.type === "turn.canceled"));
  await rt.call(principal("admin"), "admin", "expire", {
    sessionId: "s",
    before: Number(page.events.at(-1).seq),
  });
  await assert.rejects(session("events", { cursor: snap.cursor }), {
    code: "RESET_REQUIRED",
  });
  await assert.rejects(session("close"), { code: "CONFLICT" });
  await assert.rejects(
    rt.call(principal("user", "user", "outside"), "session", "get", {
      sessionId: "s",
    }),
    { code: "NOT_FOUND" },
  );
  await assert.rejects(rt.call(actor, "worker", "claim", {}), {
    code: "FORBIDDEN",
  });
});
test("persisted model retry budget, immutable request inputs, early signal", async (t) => {
  const { submit, claim, commit, control, advance, session } = await setup(t);
  const turn = await submit("one");
  await control(turn, "signal", { key: "release", value: "early" });
  const w = await claim();
  await commit(w, {
    kind: "wait",
    key: "release",
    checkpoint: { original: "xyz" },
  });
  const after = await claim();
  assert.equal(after.checkpoint.signal.value, "early");
  await commit(after, {
    kind: "prepare",
    checkpoint: { modelInput: ["original"] },
  });
  for (const n of [2, 3]) {
    advance();
    const retry = await claim();
    assert.equal(retry.attempt, n);
    assert.deepEqual(retry.checkpoint.modelInput, ["original"]);
  }
  advance();
  await claim();
  assert.equal((await session("turn", { turnId: turn })).status, "failed");
});
test("Hands result, UNKNOWN reconciliation and applied receipt survive original worker", async (t) => {
  const { rt, submit, claim, commit, execute, session, advance } = await setup(
    t,
    [{ route: "hands", name: "work", schema: {}, target: "desk" }],
  );
  const turnId = await submit("tool");
  const w = (
    await commit(await claim(), { kind: "prepare", checkpoint: { prompt: 1 } })
  ).work;
  const decision = {
    text: "",
    calls: [{ name: "work", args: {}, callId: "c1" }],
  };
  await commit(w, { kind: "decision", decision, checkpoint: { decision } });
  const job = (await execute("claim")).job;
  assert.equal(job.action, "start");
  advance();
  const retry = (await execute("claim")).job;
  assert.equal(retry.action, "recover");
  assert.equal(retry.executionId, job.executionId);
  const observe = {
    sessionId: "s",
    executionId: job.executionId,
    iteration: retry.iteration,
    status: "unknown",
    receiptId: "u",
  };
  await execute("observe", observe);
  assert.equal((await session("turn", { turnId })).reason, "reconcile");
  assert.equal(await claim(), undefined);
  await rt.call(principal("admin"), "admin", "reconcile", {
    ...observe,
    requestId: "verify",
    status: "succeeded",
    evidence: "provider",
    result: "R5",
  });
  const reentry = await claim("second");
  const resultIds = reentry.outcomes.map((r) => r.resultId);
  const apply = { kind: "apply", checkpoint: { result: "R5" }, resultIds };
  const ack = await commit(reentry, apply, "second", "applied");
  assert.deepEqual(
    await commit(reentry, apply, "second", "applied"),
    JSON.parse(JSON.stringify(ack)),
  );
  advance();
  const resumed = await claim();
  assert.equal(resumed.turnId, turnId);
  assert.equal(resumed.checkpoint.result, "R5");
  assert.equal(resumed.phase, "ready");
  assert.deepEqual(resumed.outcomes, []);
});
test("callback delivery and control races preserve original receipt", async (t) => {
  const { submit, session, claim, commit, control } = await setup(t, [
    { route: "callback", approval: true, schema: {}, name: "confirm" },
  ]);
  const turn = await submit("callback");
  const w = (await commit(await claim(), { kind: "prepare", checkpoint: {} }))
    .work;
  const calls = [{ name: "confirm", args: {}, callId: "c" }];
  await commit(w, {
    kind: "decision",
    decision: { text: "", calls },
    checkpoint: { calls },
  });
  const approve = (await session("snapshot")).interactions[0];
  await control(turn, "approve", {
    interactionId: approve.interactionId,
    approved: true,
  });
  await assert.rejects(
    control(turn, "approve", {
      interactionId: approve.interactionId,
      approved: true,
    }),
    { code: "CONFLICT" },
  );
  const interaction = (await session("snapshot")).interactions[0];
  await control(turn, "pause");
  await control(turn, "respond", {
    interactionId: interaction.interactionId,
    result: "hello",
    requestId: "one",
  });
  assert.equal(await claim(), undefined);
  await control(turn, "resume");
  assert.equal((await claim()).outcomes[0].result, "hello");
});

test("suspended parent, isolated child, application state and ordered return", async (t) => {
  const { session, submit, claim, commit } = await setup(t, [
    { name: "delegate", route: "delegate", description: "child", schema: {} },
  ]);
  const parent = await submit("root");
  const first = await claim();
  const start = await commit(first, {
    kind: "prepare",
    appState: { ticket: 13 },
    checkpoint: { stage: 1 },
  });
  await commit(start.work, {
    kind: "decision",
    checkpoint: { stage: 2 },
    decision: {
      text: "",
      calls: [{ name: "delegate", callId: "d1", args: { task: "subtask" } }],
    },
  });
  const child = await claim();
  assert.notEqual(child.threadId, "main");
  assert.deepEqual(child.appState, {});
  assert.equal(child.definition.tools.length, 0);
  assert.equal((await session("turn", { turnId: parent })).status, "waiting");
  const prepared = await commit(child, { kind: "prepare", checkpoint: {} });
  await commit(prepared.work, {
    kind: "decision",
    checkpoint: {},
    decision: { text: "child answer", calls: [] },
  });
  const resumed = await claim("other");
  assert.equal(resumed.phase, "apply");
  assert.equal(resumed.turnId, parent);
  assert.equal(resumed.appState.ticket, 13);
  assert.equal(resumed.outcomes[0].result.output, "child answer");
  assert.equal(resumed.outcomes[0].callId, "d1");
});

test("steer arriving during inference is applied before finalization", async (t) => {
  const { session, submit, claim, commit, control } = await setup(t);
  const turnId = await submit("A");
  const ready = await claim();
  const { work } = await commit(ready, { kind: "prepare", checkpoint: {} });
  const steer = await control(turnId, "steer", { input: "include B" });
  const next = await commit(work, {
    kind: "decision",
    checkpoint: {},
    decision: { text: "A", calls: [] },
  });
  assert.equal(next.work.phase, "ready");
  assert.equal(next.work.controls[0].input, "include B");
  const b = await commit(next.work, {
    kind: "prepare",
    checkpoint: {},
    consumed: [steer.requestId],
  });
  await commit(b.work, {
    kind: "decision",
    checkpoint: {},
    decision: { text: "AB", calls: [] },
  });
  assert.equal((await session("turn", { turnId })).output, "AB");
  assert.equal(
    (await session("events")).events.filter((e) => e.type === "control.applied")
      .length,
    1,
  );
});

test("handoff requires matching manifests and does not move a live operation", async (t) => {
  const { rt, session, claim, submit, commit, execute } = await setup(t, [
    {
      name: "inspect",
      description: "read",
      route: "hands",
      workspace: "source",
      target: "desk",
      schema: {},
    },
  ]);
  const beat = {
    tools: ["inspect"],
    manifest: "a".repeat(64),
    workspace: "source",
  };
  const dev = { ...principal("hands", "receiver"), target: "laptop" };
  const handoff = {
    requestId: "move",
    from: "desk",
    to: "laptop",
    manifest: beat.manifest,
    workspace: "source",
  };
  await execute("heartbeat", beat);
  await rt.call(dev, "execution", "heartbeat", {
    ...beat,
    manifest: "b".repeat(64),
  });
  await assert.rejects(session("handoff", handoff), { code: "CONFLICT" });
  await rt.call(dev, "execution", "heartbeat", beat);
  await session("handoff", handoff);
  await submit("read");
  const { work } = await commit(await claim(), {
    kind: "prepare",
    checkpoint: {},
  });
  await commit(work, {
    kind: "decision",
    checkpoint: {},
    decision: { text: "", calls: [{ name: "inspect", callId: "i", args: {} }] },
  });
  await assert.rejects(
    session("handoff", {
      ...handoff,
      from: "laptop",
      to: "desk",
      requestId: "again",
    }),
    { code: "CONFLICT" },
  );
  assert.equal((await execute("claim")).job, undefined);
  assert.equal(
    (await rt.call(dev, "execution", "claim", {})).job.name,
    "inspect",
  );
});

test("member disabled while holding a lease cannot submit a new decision", async (t) => {
  const { rt, session, claim, submit, commit } = await setup(t);
  const turnId = await submit("start");
  const { work } = await commit(await claim(), {
    kind: "prepare",
    checkpoint: {},
  });
  const disable = (revision) =>
    rt.call(principal("admin"), "admin", "access", {
      subject: "user",
      enabled: false,
      revision,
    });
  await disable(2);
  await rt.call(principal("admin"), "admin", "access", {
    subject: "user",
    enabled: true,
    revision: 1,
  });
  const receipt = await commit(work, {
    kind: "decision",
    checkpoint: {},
    decision: { text: "discarded", calls: [] },
  });
  assert.equal(receipt.stop, true);
  assert.equal((await session("turn", { turnId })).status, "interrupted");
});
test("deadline sweep cancels paused and queued work and fences a late commit", async (t) => {
  const { session, rt, advance, claim, control, commit } = await setup(t);
  const add = (requestId) =>
    session("submit", {
      requestId,
      input: "expire " + requestId,
      expiresAt: Date.now() + 1500,
    });
  const paused = await add("paused");
  await control(paused.turnId, "pause");
  const queued = await add("queued");
  advance();
  await rt.expireDue();
  for (const item of [paused, queued])
    assert.equal(
      (await session("turn", { turnId: item.turnId })).status,
      "canceled",
    );
  assert.equal(await claim(), undefined);
  const r = await session("submit", {
    requestId: "late",
    input: "late",
    expiresAt: Date.now() + 3000,
  });
  const work = await claim();
  assert.equal(work.turnId, r.turnId);
  advance();
  await assert.rejects(commit(work, { kind: "fail", reason: "late" }), {
    code: "FENCED",
  });
  await rt.expireDue();
  const { events } = await session("events", {});
  assert.equal(events.filter((e) => e.type === "turn.expired").length, 3);
});
test("invalid parameters fail before an approval or side effect", async (t) => {
  const { submit, session, execute, claim, commit } = await setup(t, [
    {
      route: "hands",
      name: "read",
      approval: true,
      target: "desk",
      schema: {
        type: "object",
        required: ["file"],
        properties: { file: { type: "string" } },
      },
    },
  ]);
  await submit("read");
  const p = await commit(await claim(), { kind: "prepare", checkpoint: {} });
  await commit(p.work, {
    kind: "decision",
    checkpoint: {},
    decision: {
      text: "",
      calls: [{ callId: "bad", name: "read", args: { file: 1 } }],
    },
  });
  assert.equal((await session("snapshot")).interactions.length, 0);
  assert.equal((await execute("claim")).job, undefined);
  const w = await claim();
  assert.equal(w.phase, "apply");
  assert.equal(w.outcomes[0].failed, true);
});
test("background result creates one report after the main task has completed", async (t) => {
  const { submit, claim, commit, session } = await setup(t, [
    { route: "delegate", name: "assign", description: "task", schema: {} },
  ]);
  const parent = await submit("request");
  const p = await commit(await claim(), { kind: "prepare", checkpoint: {} });
  await commit(p.work, {
    kind: "decision",
    checkpoint: {},
    decision: {
      text: "",
      calls: [
        {
          callId: "d",
          name: "assign",
          args: { task: "work", background: true },
        },
      ],
    },
  });
  const a = await claim(),
    b = await claim();
  const child = a.turnId === parent ? b : a;
  const w = a.turnId === parent ? a : b;
  const applied = await commit(w, {
    kind: "apply",
    checkpoint: {},
    resultIds: [w.outcomes[0].resultId],
  });
  const finish = async (work, text) => {
    const { work: model } = await commit(work, {
      kind: "prepare",
      checkpoint: {},
    });
    const data = {
      kind: "decision",
      checkpoint: {},
      decision: { text, calls: [] },
    };
    const id = randomUUID();
    await commit(model, data, "agent", id);
    await commit(model, data, "agent", id);
  };
  await finish(applied.work, "working");
  await finish(child, "ready");
  const report = await claim();
  assert.equal(report.business.sourceTurnId, child.turnId);
  assert.equal(report.threadId, "main");
  assert.equal((await session("snapshot")).turns.length, 3);
});

async function complete(s, text) {
  const turnId = await s.submit(text);
  const work = await s.claim();
  assert.equal(work.turnId, turnId);
  const model = await s.commit(work, {
    kind: "prepare",
    checkpoint: { secret: "private request" },
  });
  await s.commit(model.work, {
    kind: "decision",
    checkpoint: { privateFrame: text },
    appState: { record: text },
    decision: { text: "answer " + text, calls: [] },
  });
  return turnId;
}

test("session history survives event retention and has independent scoped cursors", async (t) => {
  const s = await setup(t);
  const id = await complete(s, "one");
  const events = await s.session("events");
  const page = await s.session("history", { limit: 1 });
  assert.notEqual(page.items[0].messageId, id);
  assert.equal(page.items[0].turnId, id);
  assert.equal(
    page.items[0].messageId,
    (await s.session("turn", { turnId: id })).messageId,
  );
  assert.equal(page.items[0].text, "one");
  assert.equal(page.hasMore, true);
  assert.equal(page.events, undefined);
  await assert.rejects(s.session("events", { cursor: page.cursor }));
  await assert.rejects(s.session("history", { cursor: events.cursor }));
  await assert.rejects(
    s.session("history", { threadId: "main", cursor: page.cursor }),
  );
  const snap = await s.session("snapshot");
  const history = await s.session("history");
  assert.deepEqual(
    history.items.map((x) => [x.role, x.text]),
    [
      ["user", "one"],
      ["assistant", "answer one"],
    ],
  );
  const meta = await s.session("checkpoints");
  assert.doesNotMatch(
    JSON.stringify([history, snap, events, meta]),
    /privateFrame|private request|appState|checkpoint/,
  );
  await s.rt.call(principal("admin"), "admin", "expire", {
    sessionId: "s",
    before: Number(snap.sequence),
  });
  await assert.rejects(s.session("events"), { code: "RESET_REQUIRED" });
  const end = await s.session("history", { cursor: page.cursor });
  assert.deepEqual(end.items, [history.items[1]]);
  assert.equal(end.cursor, null);
  await s.session("openThread", { threadId: "other", requestId: "open" });
  await s.submit("other message", "other");
  assert.deepEqual(
    (await s.session("history", { threadId: "main" })).items,
    history.items,
  );
});

test("a failed Session projection rolls back the execution, receipt and notifications", async (t) => {
  const s = await setup(t);
  const id = await s.submit("question");
  const { work } = await s.commit(await s.claim(), {
    kind: "prepare",
    checkpoint: {},
  });
  const command = {
    kind: "decision",
    decision: { text: "answer", calls: [] },
    checkpoint: { saved: true },
  };
  const before = await s.session("snapshot");
  let notifications = 0;
  s.rt.notifications.add(() => notifications++);
  const sql = (q) => s.rt.db.transact((tx) => tx.exec(q));
  await sql(
    "CREATE TRIGGER reject_history BEFORE INSERT ON agentrt_messages BEGIN SELECT RAISE(ABORT, 'projection failed'); END",
  );
  await assert.rejects(
    s.commit(work, command, "agent", "final"),
    /projection failed/,
  );
  assert.deepEqual(await s.session("snapshot"), before);
  assert.equal((await s.session("checkpoints")).items.length, 0);
  assert.equal(notifications, 0);
  await sql("DROP TRIGGER reject_history");
  const receipt = await s.commit(work, command, "agent", "final");
  assert.deepEqual(await s.commit(work, command, "agent", "final"), receipt);
  assert.equal(notifications, 1);
  assert.equal((await s.session("history")).items.length, 2);
  assert.equal((await s.session("checkpoints")).items.length, 1);
  assert.equal((await s.session("turn", { turnId: id })).status, "succeeded");
});

test("restore appends a fenced Thread baseline without rewinding history or replaying tools", async (t) => {
  const s = await setup(t);
  await complete(s, "v1");
  await complete(s, "v2");
  const {
    items: [first],
    headPosition,
  } = await s.session("checkpoints", { limit: 1 });
  assert.ok(headPosition > first.position);
  const history = await s.session("history");
  const restore = {
    position: first.position,
    expectedPosition: headPosition,
    requestId: "restore",
  };
  await assert.rejects(
    s.session("restore", { ...restore, expectedPosition: first.position }),
    { code: "CONFLICT" },
  );
  await s.session("share", {
    subject: "author",
    role: "editor",
    requestId: "share",
  });
  await assert.rejects(
    s.rt.call(principal("user", "author"), "session", "restore", {
      sessionId: "s",
      ...restore,
    }),
    { code: "FORBIDDEN" },
  );
  const queued = await s.submit("in flight");
  await assert.rejects(s.session("restore", restore), { code: "CONFLICT" });
  await assert.rejects(
    s.session("fork", {
      requestId: "fork",
      threadId: "branch",
      position: first.position,
    }),
    { code: "CONFLICT" },
  );
  await s.control(queued, "cancel");
  const installed = await s.session("restore", restore);
  assert.ok(installed.position > headPosition);
  assert.deepEqual(await s.session("restore", restore), installed);
  await assert.rejects(
    s.session("restore", { ...restore, requestId: "late" }),
    { code: "CONFLICT" },
  );
  assert.deepEqual(
    (await s.session("history")).items.slice(0, 4),
    history.items,
  );
  assert.equal(
    (await s.session("checkpoints", { after: headPosition })).items.length,
    1,
  );
  await s.session("fork", {
    requestId: "fork",
    threadId: "branch",
    position: headPosition,
  });
  await assert.rejects(
    s.session("restore", {
      ...restore,
      threadId: "branch",
      expectedPosition: 0,
    }),
    { code: "CONFLICT" },
  );
  await s.submit("after restore");
  const restored = await s.claim();
  assert.deepEqual(restored.checkpoint, { privateFrame: "v1" });
  assert.deepEqual(restored.appState, { record: "v1" });
  assert.ok(restored.epoch > 2);
  await s.submit("on branch", "branch");
  const branch = await s.claim();
  assert.deepEqual(branch.checkpoint, { privateFrame: "v2" });
  assert.deepEqual(branch.appState, { record: "v2" });
  assert.equal(branch.epoch, 1);
});

test("session removal cleans up message and checkpoint data", async (t) => {
  const s = await setup(t);
  await complete(s, "remove");
  await s.session("close");
  await s.rt.call(principal("admin"), "admin", "purge", { sessionId: "s" });
  for (const table of [
    "agentrt_messages",
    "agentrt_checkpoints",
    "agentrt_steps",
  ])
    assert.equal(
      await s.rt.db.transact((tx) =>
        tx.one("SELECT 1 FROM " + table + " WHERE sid='s'"),
      ),
      undefined,
    );
});

test("lost owners before prepare are bounded independently of the model budget", async (t) => {
  const s = await setup(t);
  const first = await s.submit("crashes before prepare");
  const second = await s.submit("must advance");
  let w;
  for (let n = 0; n <= 3; n++) {
    w = await s.claim("owner" + n);
    assert.equal(w.turnId, first);
    await s.rt.call(principal("worker", "owner" + n), "worker", "renew", w);
    s.advance();
  }
  assert.equal(await s.claim(), undefined);
  const current = await s.session("turn", { turnId: first });
  assert.equal(current.status, "failed");
  assert.equal(current.recovery.consecutiveLostRuns, 4);
  assert.equal(current.recovery.lastProgressRevision, 0);
  assert.equal(current.modelCalls, 0);
  assert.equal((await s.claim()).turnId, second);
  await assert.rejects(
    s.commit(w, { kind: "prepare", checkpoint: {} }, "owner3"),
    { code: "FENCED" },
  );
});

test("durable progress resets the ownership limit and a normal signal wait costs no loss", async (t) => {
  const s = await setup(t, [], { maxLostRuns: 1 });
  const turnId = await s.submit("recover");
  await s.claim();
  s.advance();
  const w = await s.claim();
  await s.commit(w, { kind: "wait", key: "a", checkpoint: { point: 1 } });
  s.advance();
  await s.control(turnId, "signal", { key: "a", value: 1 });
  const next = await s.claim();
  assert.equal(next.checkpoint.signal.value, 1);
  s.advance();
  const retry = await s.claim();
  assert.equal(retry.turnId, turnId);
  assert.equal(
    (await s.session("turn", { turnId })).recovery.consecutiveLostRuns,
    1,
  );
  const m = (
    await s.commit(retry, { kind: "prepare", checkpoint: { point: 2 } })
  ).work;
  assert.equal(
    (await s.session("turn", { turnId })).recovery.consecutiveLostRuns,
    0,
  );
  s.advance();
  const last = await s.claim();
  assert.equal(last.attempt, 2);
  await s.commit(last, {
    kind: "decision",
    decision: { text: "done", calls: [] },
    checkpoint: {},
  });
  assert.equal((await s.session("turn", { turnId })).status, "succeeded");
});

test("an unsafe local call stays in reconciliation on exhausted owner loss", async (t) => {
  const s = await setup(t, [{ name: "book", route: "local", schema: {} }], {
    maxLostRuns: 0,
  });
  const turnId = await s.submit("once");
  const next = await s.submit("later");
  const m = (
    await s.commit(await s.claim(), { kind: "prepare", checkpoint: {} })
  ).work;
  await s.commit(m, {
    kind: "decision",
    checkpoint: {},
    decision: {
      text: "",
      calls: [{ callId: "book-a", name: "book", args: {} }],
    },
  });
  const w = await s.claim();
  s.advance();
  assert.equal(await s.claim(), undefined);
  const view = await s.session("turn", { turnId });
  assert.equal(view.reason, "reconcile");
  assert.equal(view.tools[0].status, "unknown");
  assert.equal(await s.claim(), undefined);
  await s.rt.call(principal("admin"), "admin", "reconcile", {
    sessionId: "s",
    executionId: w.locals[0].executionId,
    requestId: "recon",
    evidence: "ticket",
    status: "succeeded",
    result: "ok",
  });
  const apply = await s.claim();
  assert.equal(apply.turnId, turnId);
  assert.equal(apply.outcomes[0].result, "ok");
  assert.notEqual(next, turnId);
});

test("count consecutive owner losses across SQLite close and runtime restart", async (t) => {
  const dir = await mkdtemp(join(tmpdir(), "agentrt-resume-"));
  try {
    const { submit, claim, restart, advance, session } = await setup(t, [], {
      file: join(dir, "test.db"),
      maxLostRuns: 1,
    });
    const turnId = await submit("one"),
      b = await submit("two");
    await claim();
    advance();
    await claim("other");
    await restart();
    advance();
    assert.equal(await claim(), undefined);
    const view = await session("turn", { turnId });
    assert.equal(view.status, "failed");
    assert.equal(view.recovery.consecutiveLostRuns, 2);
    assert.equal((await claim()).turnId, b);
  } finally {
    await rm(dir, { force: true, recursive: true });
  }
});
test("a committed response survives loss, matching tools stay distinct and are applied once", async (t) => {
  const { session, submit, commit, claim, execute, advance } = await setup(t, [
    { name: "work", schema: {}, route: "hands", target: "desk" },
  ]);
  const turnId = await submit("two calls");
  const model = (
    await commit(await claim(), {
      kind: "prepare",
      checkpoint: { secret: "private-input" },
      appState: { a: 2 },
    })
  ).work;
  const calls = ["c1", "c2"].map((callId) => ({
    callId,
    name: "work",
    args: { value: "secret-argument" },
  }));
  const response = {
    kind: "response",
    decision: { text: "", calls },
    checkpoint: { trace: "private-output" },
    rawResponse: { signature: "provider-secret" },
    usage: { input: 5, output: 3, costMicros: 12 },
  };
  const ack = await commit(model, response, "agent", "m1");
  assert.equal(ack.work.phase, "decide");
  assert.deepEqual(
    await commit(model, response, "agent", "m1"),
    JSON.parse(JSON.stringify(ack)),
  );
  await assert.rejects(
    commit(model, { ...response, usage: {} }, "agent", "m1"),
    { code: "CONFLICT" },
  );
  assert.equal((await execute("claim")).job, undefined);
  advance();
  const next = await claim("new");
  assert.equal(next.phase, "decide");
  assert.deepEqual(next.operation, model.operation);
  await assert.rejects(
    commit(
      next,
      { kind: "decision", decision: { text: "fake", calls: [] } },
      "new",
    ),
    { code: "CONFLICT" },
  );
  await commit(next, { kind: "decision" }, "new");
  const jobs = [(await execute("claim")).job, (await execute("claim")).job];
  assert.notEqual(jobs[0].operationId, jobs[1].operationId);
  for (const job of jobs.reverse()) {
    assert.equal(job.stepId, model.operation.stepId);
    const packet = {
      sessionId: "s",
      executionId: job.executionId,
      iteration: job.iteration,
      status: "succeeded",
      receiptId: job.executionId,
      result: job.callId,
    };
    const r = await execute("observe", packet);
    assert.deepEqual(await execute("observe", packet), r);
  }
  const apply = await claim();
  assert.deepEqual(
    apply.outcomes.map((x) => x.result),
    ["c1", "c2"],
  );
  assert.deepEqual(apply.appState, { a: 2 });
  const data = {
    kind: "apply",
    resultIds: apply.outcomes.map((x) => x.resultId),
    checkpoint: { done: true },
  };
  await commit(apply, data, "agent", "apply1");
  await commit(apply, data, "agent", "apply1");
  advance();
  const resume = await claim();
  assert.deepEqual(resume.checkpoint, { done: true });
  assert.equal(resume.phase, "ready");
  const graph = await session("graph", { turnId });
  assert.equal(graph.operations.length, 3);
  for (const op of graph.operations) {
    assert.equal(op.attempts.length, 1);
    assert.ok(op.appliedAt);
    assert.ok(op.resultId);
    if (op.kind === "tool")
      assert.equal(op.parentOperationId, model.operation.operationId);
  }
  assert.doesNotMatch(
    JSON.stringify(graph),
    /private-|provider-secret|secret-argument/,
  );
  assert.equal((await session("usage")).modelCostMicros, 12);
});
for (const damage of ["missing", "version", "hash"])
  test("stop instead of replaying a " + damage + " journal", async (t) => {
    const { db, submit, commit, claim, advance, session } = await setup(t);
    const turnId = await submit("inspect");
    await commit(await claim(), {
      kind: "prepare",
      checkpoint: { s: "original" },
    });
    await db.transact(async (tx) => {
      if (damage === "missing")
        return tx.exec("DELETE FROM agentrt_steps WHERE kind='claim'");
      const row = await tx.one(
        "SELECT payload FROM agentrt_steps WHERE kind='prepare'",
      );
      const f = JSON.parse(row.payload);
      if (damage === "version") f.version++;
      else f.delta.checkpoint.s = "changed";
      await tx.exec(
        "UPDATE agentrt_steps SET payload=? WHERE kind='prepare'",
        JSON.stringify(f),
      );
    });
    advance();
    assert.equal(await claim(), undefined);
    assert.equal(
      (await session("turn", { turnId })).reason,
      "journal_incompatible",
    );
  });
test("journal restores a compacted baseline plus deltas and preserves the live inbox", async (t) => {
  const { db, submit, commit, claim, control, advance, session } =
    await setup(t);
  const turnId = await submit("wait");
  for (let n = 1; n <= 9; n++) {
    const work = await claim();
    await control(turnId, "signal", { key: "go", value: n });
    await commit(work, {
      kind: "wait",
      key: "go",
      checkpoint: { n },
      appState: { n },
    });
  }
  const last = await claim();
  assert.equal(last.checkpoint.signal.value, 9);
  await db.transact(async (tx) => {
    for (const table of ["agentrt_turns", "agentrt_threads"]) {
      const row = await tx.one("SELECT payload FROM " + table);
      const state = JSON.parse(row.payload);
      state.checkpoint = {};
      state.appState = {};
      await tx.exec(
        "UPDATE " + table + " SET payload=?",
        JSON.stringify(state),
      );
    }
  });
  await control(turnId, "steer", { input: "new message" });
  advance();
  const recovered = await claim();
  assert.deepEqual(recovered.checkpoint, last.checkpoint);
  assert.deepEqual(recovered.appState, { n: 9 });
  assert.equal(recovered.controls[0].input, "new message");
  assert.equal((await session("graph", { turnId })).operations.length, 9);
});
test("model retries share a logical operation, meter each response and respect the frozen token cap", async (t) => {
  const { claim, commit, session, advance } = await setup(t, [], {
    maxTokensPerTurn: 10,
  });
  await assert.rejects(
    session("submit", {
      requestId: "more",
      input: "more",
      maxTokensPerTurn: 11,
    }),
  );
  const { turnId } = await session("submit", {
    input: "x",
    requestId: "x",
    maxTokensPerTurn: 6,
  });
  const first = (
    await commit(await claim(), { kind: "prepare", checkpoint: { n: 1 } })
  ).work;
  await commit(first, {
    kind: "fail",
    retry: true,
    reason: "broken stream",
    usage: { input: 2, output: 1 },
  });
  advance();
  const second = await claim();
  assert.equal(second.operation.operationId, first.operation.operationId);
  assert.notEqual(second.operation.attemptId, first.operation.attemptId);
  await commit(second, {
    kind: "fail",
    retry: true,
    reason: "broken stream",
    usage: { input: 2, output: 1 },
  });
  advance();
  assert.equal(await claim(), undefined);
  const graph = await session("graph", { turnId });
  assert.equal(graph.remaining.tokens, 0);
  assert.equal(graph.operations[0].attempts.length, 2);
  assert.equal(graph.output, "Token budget exhausted");
  const usage = await session("usage");
  assert.equal(usage.logicalModelCalls, 1);
  assert.equal(usage.modelAttempts, 2);
  assert.equal(usage.inputTokens, 4);
});

test("paused timer with a late signal resumes at the deadline and saves the signal for the next wait", async (t) => {
  const { submit, claim, control, commit, session, advance, now } =
    await setup(t);
  const turnId = await submit("timer");
  await commit(await claim(), {
    kind: "wait",
    key: "k",
    wakeAt: now() + 1000,
    checkpoint: {},
  });
  await control(turnId, "pause");
  advance();
  await control(turnId, "signal", { key: "k", value: "late" });
  assert.equal(await claim(), undefined);
  await control(turnId, "resume");
  const work = await claim();
  assert.equal(work.checkpoint.signal.timeout, true);
  await commit(work, { kind: "wait", key: "k", checkpoint: {} });
  assert.equal((await claim()).checkpoint.signal.value, "late");
  const [a, b] = (await session("graph", { turnId })).operations;
  assert.equal(a.kind, "timer");
  assert.equal(b.kind, "interaction");
  assert.ok(a.appliedAt && b.appliedAt);
});
test("canceling an uncertain tool keeps evidence and cannot re-open a terminal Turn", async (t) => {
  const { submit, claim, commit, control, execute, session, rt } = await setup(
    t,
    [{ name: "work", schema: {}, route: "hands", target: "desk" }],
  );
  const turnId = await submit("remote");
  const work = (
    await commit(await claim(), { kind: "prepare", checkpoint: {} })
  ).work;
  await commit(work, {
    kind: "decision",
    decision: { text: "", calls: [{ callId: "job", name: "work", args: {} }] },
    checkpoint: {},
  });
  const { job } = await execute("claim");
  const lost = {
    sessionId: "s",
    executionId: job.executionId,
    iteration: job.iteration,
    status: "unknown",
    reason: "provider timed out",
    receiptId: "r",
  };
  await execute("observe", lost);
  await control(turnId, "cancel");
  assert.equal((await session("turn", { turnId })).status, "canceling");
  assert.equal((await execute("claim")).job, undefined);
  await rt.call(principal("admin"), "admin", "reconcile", {
    ...lost,
    requestId: "resolve",
    evidence: "record-1",
    status: "succeeded",
    result: "paid",
  });
  const graph = await session("graph", { turnId });
  assert.equal(graph.status, "canceled");
  const tool = graph.operations.find((o) => o.kind === "tool");
  assert.equal(tool.status, "succeeded");
  assert.equal(tool.appliedAt, undefined);
  assert.equal(tool.attempts[0].status, "unknown");
  assert.equal((await execute("observe", lost)).status, "unknown");
  assert.equal(await claim(), undefined);
});
test("account for model, compaction and tools by lease without exposing inputs", async (t) => {
  const { submit, claim, commit, session, execute } = await setup(
    t,
    [{ name: "work", schema: {}, route: "hands", target: "desk" }],
    {
      prices: {
        inputMicrosPerMillion: 500000,
        outputMicrosPerMillion: 1000000,
      },
    },
  );
  const turnId = await submit("metered");
  const first = (
    await commit(await claim(), {
      kind: "prepare",
      purpose: "compaction",
      checkpoint: {},
    })
  ).work;
  await commit(first, {
    kind: "decision",
    decision: { text: "", calls: [{ name: "work", callId: "job", args: {} }] },
    usage: { input: 6, output: 2 },
    checkpoint: {},
  });
  const { job } = await execute("claim");
  await execute("observe", {
    sessionId: "s",
    receiptId: "r",
    executionId: job.executionId,
    iteration: job.iteration,
    status: "succeeded",
    usage: { costMicros: 7 },
  });
  const u = await session("usage", { runId: first.runId, turnId });
  assert.equal(u.modelCostMicros, 5);
  assert.equal(u.toolCostMicros, 7);
  assert.equal(u.compactionAttempts, 1);
  assert.equal(u.toolAttempts, 1);
  assert.equal((await session("usage", { runId: "no-run" })).modelAttempts, 0);
});

test("typed worker selects its pinned Agent before claim even on an upgraded store", async (t) => {
  const dir = await mkdtemp(join(tmpdir(), "agentrt-route-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const { db, session, submit, restart } = await setup(t, [], {
    file: join(dir, "test.db"),
  });
  const one = await submit("first");
  await db.transact(async (tx) => {
    await tx.exec("DROP INDEX agentrt_route_agents");
    await tx.exec("ALTER TABLE agentrt_turn_routes DROP COLUMN agent_id");
  });
  const rt = await restart({ id: "second" });
  await session("create", { sessionId: "two", agentId: "second" });
  const two = (
    await session("submit", {
      sessionId: "two",
      input: "second",
      requestId: "new",
    })
  ).turnId;
  const spec = defineAgent({
    definition: { ...definition, id: "second" },
    decode: (state) => state,
    ready: (ctx) => ctx.complete("ok"),
  });
  const request = spec.handle.binding;
  assert.deepEqual(request, {
    harness: "probe",
    stateVersion: "1",
    agentId: "second",
    definitionVersion: "v1",
  });
  assert.throws(
    () =>
      new AgentWorker(
        "http://localhost",
        "token",
        "probe",
        "1",
        spec.handle,
        "wrong",
      ),
    /binding/,
  );
  const p = principal("worker", "typed");
  const restricted = { ...p, agentIds: ["default"] };
  await assert.rejects(rt.call(restricted, "worker", "claim", request), {
    code: "FORBIDDEN",
  });
  const work = (await rt.call(p, "worker", "claim", request)).work;
  assert.equal(work.turnId, two);
  await assert.rejects(rt.call(restricted, "worker", "renew", work), {
    code: "FORBIDDEN",
  });
  const original = (
    await rt.call(restricted, "worker", "claim", {
      harness: "probe",
      stateVersion: "1",
    })
  ).work;
  assert.equal(original.turnId, one);
  assert.equal(original.definition.id, "default");
  assert.equal(original.epoch, 1);
});

test("the model lease cannot observe new controls addressed to the Agent", async (t) => {
  const { rt, submit, claim, commit, control } = await setup(t, [], {
    modelExecution: "worker",
  });
  const turnId = await submit("input");
  await commit(await claim(), {
    kind: "prepare",
    checkpoint: {},
    modelInput: {},
  });
  const p = { ...principal("worker", "dedicated"), workerRole: "model" };
  const { work } = await rt.call(p, "worker", "claim", {
    harness: "probe",
    stateVersion: "1",
  });
  await control(turnId, "steer", { input: "private" });
  assert.deepEqual((await rt.call(p, "worker", "renew", work)).controls, []);
  await rt.call(p, "worker", "commit", {
    ...work,
    commitId: "answer",
    kind: "response",
    decision: { text: "done", calls: [] },
    checkpoint: {},
  });
  assert.equal((await claim()).controls[0].input, "private");
});

test("model-only queue uses committed inputs, independent expiry and an idempotent response after the Agent exits", async (t) => {
  const { rt, submit, claim, commit, session, advance } = await setup(t, [], {
    modelExecution: "worker",
  });
  const turnId = await submit("cloud");
  const first = await claim();
  const prepare = {
    kind: "prepare",
    checkpoint: { prompt: "v1" },
    appState: { private: 1 },
    modelInput: { messages: ["v1"] },
  };
  const receipt = await commit(first, prepare, "agent", "prepare1");
  assert.equal(receipt.work, null);
  assert.equal(receipt.status, "queued");
  assert.deepEqual(await commit(first, prepare, "agent", "prepare1"), receipt);
  assert.equal(await claim(), undefined);
  const model = { ...principal("worker", "dedicated"), workerRole: "model" };
  const request = { harness: "probe", stateVersion: "1" };
  const take = async (p = model) =>
    (await rt.call(p, "worker", "claim", request)).work;
  assert.equal(await take({ ...model, modelRoutes: ["other"] }), undefined);
  const a = await take();
  assert.deepEqual(a.appState, {});
  assert.equal(a.attempt, 1);
  assert.equal(a.phase, "model");
  assert.equal(
    (await rt.call(model, "worker", "preview", { ...a, text: "partial" }))
      .accepted,
    true,
  );
  advance();
  const b = await take();
  assert.equal(b.attempt, 2);
  assert.deepEqual(b.modelInput, prepare.modelInput);
  assert.equal(a.operation.operationId, b.operation.operationId);
  assert.notEqual(a.operation.attemptId, b.operation.attemptId);
  const respond = (w) =>
    rt.call(model, "worker", "commit", {
      ...w,
      commitId: "response",
      kind: "response",
      decision: { text: "complete", calls: [] },
      checkpoint: { done: 1 },
    });
  await assert.rejects(respond(a), { code: "FENCED" });
  const ack = await respond(b);
  assert.deepEqual(await respond(b), ack);
  assert.equal(await take(), undefined);
  const next = await claim("replacement");
  assert.equal(next.phase, "decide");
  assert.deepEqual(next.appState, { private: 1 });
  await commit(next, { kind: "decision" }, "replacement");
  const graph = await session("graph", { turnId });
  assert.equal(graph.output, "complete");
  assert.deepEqual(
    graph.operations[0].attempts.map((a) => a.status),
    ["lost", "succeeded"],
  );
});
test("claim gates queue, version and required capabilities before leasing", async (t) => {
  const { rt, submit, claim } = await setup(t, [], {
    queue: "batch",
    requiredCapabilities: ["files", "state"],
  });
  await submit("x");
  assert.equal(await claim(), undefined);
  const take = async (versions, capabilities) =>
    (
      await rt.call(
        {
          ...principal("worker"),
          queues: ["batch"],
          definitionVersions: versions,
          capabilities,
        },
        "worker",
        "claim",
        { harness: "probe", stateVersion: "1" },
      )
    ).work;
  assert.equal(await take(["v2"], ["state", "files"]), undefined);
  assert.equal(await take(["v1"], ["files"]), undefined);
  assert.equal((await take(["v1"], ["state", "files"])).input, "x");
});

test("a declared Agent dispatches an activity, applies a receipt, waits, infers and completes from typed state", async (t) => {
  const activity = {
    name: "inspect",
    route: "callback",
    activity: true,
    schema: {},
  };
  const { session, submit, claim, commit, control, advance } = await setup(t, [
    activity,
  ]);
  const turnId = await submit("explicit");
  const agent = defineAgent({
    definition: { ...definition, tools: [activity] },
    decode: (v) => v,
    ready(ctx) {
      const s = ctx.state;
      if (s.modelResult) return ctx.complete("received " + s.modelResult.text);
      if (s.signal) return ctx.infer({ prompt: s.signal.value });
      if (s.answer) return ctx.wait("release");
      return ctx.tools({ callId: "job", name: "inspect", args: {} });
    },
    apply(ctx) {
      ctx.state.answer = ctx.outcomes[0].result;
      ctx.businessState.checked = true;
      return ctx.apply();
    },
    model(ctx) {
      return ctx.respond("ok", [], { input: 10, output: 3 });
    },
  });
  const step = async (work) =>
    commit(
      work,
      await agent.handle(work, new AbortController().signal, async () => {}),
    );
  const first = await claim();
  await assert.rejects(
    agent.handle({
      ...first,
      definition: { ...first.definition, version: "other" },
    }),
    /definition mismatch/,
  );
  await step(first);
  const pending = (await session("snapshot")).interactions[0];
  await control(turnId, "respond", {
    interactionId: pending.interactionId,
    result: "yes",
  });
  const apply = await claim();
  advance();
  const resumed = await claim();
  assert.deepEqual(resumed.outcomes, apply.outcomes);
  const after = (await step(resumed)).work;
  assert.equal(after.appState.checked, true);
  await step(after);
  await control(turnId, "signal", { key: "release", value: "start" });
  const model = (await step(await claim())).work;
  assert.equal(model.modelInput.prompt, "start");
  const done = (await step(model)).work;
  assert.equal((await step(done)).status, "succeeded");
  const graph = await session("graph", { turnId });
  assert.deepEqual(
    graph.operations.map((x) => x.kind),
    ["activity", "interaction", "model"],
  );
  assert.equal(graph.output, "received ok");
});

test("TypeScript adapters preserve the original native request, skills and ordered results across instances", async (t) => {
  const { submit, commit, claim, execute, advance, session } = await setup(
    t,
    [{ name: "inspect", schema: {}, route: "hands", target: "desk" }],
    { skills: { read: "rev3" } },
  );
  const turnId = await submit("x");
  const run = async (work, params = {}) => {
    const step = typescriptAdapter({
      baseURL: "http://localhost",
      model: "local",
      apiKey: "fixture",
      stream: false,
    });
    const result = await step(
      structuredClone({ ...work, ...params }),
      new AbortController().signal,
      async () => {},
    );
    return (await commit(work, { ...result, materials: params.documents }))
      .work;
  };
  const original = await run(await claim(), {
    documents: [{ name: "docs", content: "version one", version: "1" }],
  });
  assert.equal(original.checkpoint.skills.read, "rev3");
  advance();
  const retry = await claim();
  assert.deepEqual(retry.modelInput, original.modelInput);
  assert.match(JSON.stringify(retry.modelInput), /version one/);
  let count = 0;
  t.mock.method(globalThis, "fetch", async (url, config) => {
    const input = JSON.parse(config.body);
    if (++count === 1)
      return Response.json({
        choices: [
          {
            finish_reason: "tool_calls",
            message: {
              role: "assistant",
              tool_calls: ["one", "two"].map((id) => ({
                id,
                type: "function",
                function: { name: "inspect", arguments: "{}" },
              })),
            },
          },
        ],
      });
    assert.deepEqual(
      input.messages
        .filter((m) => m.role === "tool")
        .map((x) => x.tool_call_id),
      ["one", "two"],
    );
    assert.match(JSON.stringify(input.messages.at(-1)), /version two/);
    return Response.json({
      choices: [
        {
          finish_reason: "stop",
          message: { role: "assistant", content: "done" },
        },
      ],
    });
  });
  await run(retry);
  const jobs = [(await execute("claim")).job, (await execute("claim")).job];
  for (const x of jobs.reverse())
    await execute("observe", {
      sessionId: "s",
      receiptId: x.executionId,
      executionId: x.executionId,
      iteration: x.iteration,
      status: "succeeded",
      result: 3,
    });
  const ready = await run(await claim());
  await run(
    await run(ready, {
      documents: [{ name: "docs", content: "version two", version: "2" }],
    }),
  );
  const g = await session("graph", { turnId });
  assert.equal(g.output, "done");
  assert.equal(g.operations.filter((x) => x.kind === "retrieval").length, 2);
  assert.doesNotMatch(JSON.stringify(g), /version one/);
});
test("unreadable context suspends before model use and can resume with restored permissions", async (t) => {
  const { submit, claim, commit, session, control } = await setup(t);
  const turnId = await submit("context");
  await commit(await claim(), { kind: "suspend" });
  assert.equal(
    (await session("turn", { turnId })).reason,
    "context_unavailable",
  );
  assert.equal(await claim(), undefined);
  await control(turnId, "resume");
  assert.equal((await claim()).phase, "ready");
});

test("join shares a logical Turn, serializes a public state update and holds the FIFO until everyone is done", async (t) => {
  const { session, claim, commit, submit } = await setup(t, [], {
    handlers: {
      help: { concurrency: "join" },
      single: { concurrency: "reject" },
    },
  });
  const request = { requestId: "start", input: "main" };
  const first = await session("submit", request);
  assert.equal(first.disposition, "started");
  assert.notEqual(first.turnId, first.messageId);
  const primary = await claim();
  const busy = await session("submit", {
    handler: "single",
    requestId: "deny",
    input: "no",
  });
  assert.equal(busy.disposition, "rejected");
  const queued = await submit("later");
  const join = await session("submit", {
    handler: "help",
    requestId: "help",
    input: "note",
  });
  assert.equal(join.turnId, first.turnId);
  assert.notEqual(join.messageId, first.messageId);
  assert.equal(join.disposition, "joined");
  const assistant = await claim("colleague");
  assert.equal(assistant.turnId, join.participantId);
  assert.equal(assistant.handler, "help");
  assert.deepEqual(assistant.observable, primary.observable);
  const patch = {
    baseVersion: 0,
    patch: [{ op: "add", path: "/progress", value: [1] }],
  };
  const wait = await commit(primary, {
    kind: "complete",
    text: "done",
    appState: { secret: "private-state" },
    checkpoint: {},
    stateChange: patch,
  });
  assert.equal(wait.status, "waiting");
  assert.equal(await claim(), undefined);
  const final = {
    kind: "complete",
    text: "note",
    checkpoint: {},
    stateChange: patch,
  };
  await assert.rejects(commit(assistant, final, "colleague"), {
    code: "CONFLICT",
  });
  const snapshot = await session("snapshot");
  assert.doesNotMatch(JSON.stringify(snapshot), /private-state/);
  const latest = snapshot.threads.find((x) => x.threadId === "main").observable;
  assert.deepEqual(latest, applyStateChange(primary.observable, patch));
  final.stateChange = {
    baseVersion: latest.version,
    patch: [{ op: "add", path: "/progress/-", value: 2 }],
  };
  await commit(assistant, final, "colleague");
  assert.equal(
    (await session("turn", { turnId: first.turnId })).status,
    "succeeded",
  );
  assert.equal((await claim()).turnId, queued);
  const events = (
    await session("events", { cursor: first.cursor })
  ).events.filter((x) => x.type === "state.patch");
  assert.equal(events.length, 2);
  assert.throws(() => applyStateChange(primary.observable, events[1].data), {
    code: "RESET_REQUIRED",
  });
  assert.deepEqual(
    applyStateChange(latest, events[1].data).value.progress,
    [1, 2],
  );
});
test("editing is revision guarded, withdrawal removes the input from history and batch cancel is idempotent", async (t) => {
  const { submit, claim, control, session, rt } = await setup(t);
  const active = await submit("first");
  await claim();
  const b = await submit("before"),
    c = await submit("removed");
  await session("share", {
    subject: "other",
    role: "editor",
    requestId: "member",
  });
  await assert.rejects(
    rt.call(principal("user", "other"), "session", "control", {
      sessionId: "s",
      action: "edit",
      requestId: "edit",
      turnId: b,
      input: "foreign",
      expectedInputRevision: 1,
    }),
  );
  await control(b, "edit", { expectedInputRevision: 1, input: "updated" });
  await assert.rejects(
    control(b, "edit", { expectedInputRevision: 1, input: "stale" }),
    { code: "CONFLICT" },
  );
  await control(c, "withdraw", { expectedInputRevision: 1 });
  const last = await session("history", { direction: "backward", limit: 1 });
  assert.equal(last.items[0].text, "updated");
  assert.equal(last.items[0].inputRevision, 2);
  assert.equal(
    (await session("history", { direction: "backward", cursor: last.cursor }))
      .items[0].text,
    "first",
  );
  await assert.rejects(session("history", { cursor: last.cursor }));
  await control(active, "inject", {
    sourceTurnId: b,
    expectedInputRevision: 2,
  });
  const cmd = { turnIds: [b, active], requestId: "cancel-both" };
  assert.deepEqual(
    await session("cancelBatch", cmd),
    await session("cancelBatch", cmd),
  );
  assert.equal(await claim(), undefined);
});
test("the public state patch is atomic and a former member cannot resubscribe", async (t) => {
  const { submit, claim, commit, session, rt } = await setup(t);
  await session("share", {
    subject: "viewer",
    role: "viewer",
    requestId: "member",
  });
  const get = () =>
    rt.call(principal("user", "viewer"), "session", "snapshot", {
      sessionId: "s",
    });
  const initial = await get();
  await submit("public");
  const work = await claim();
  const patch = [
    { op: "add", path: "/a~1b", value: { x: 1 } },
    { op: "copy", from: "/a~1b", path: "/copy" },
    { op: "move", from: "/copy/x", path: "/copy/y" },
    { op: "test", path: "/copy/y", value: 1 },
  ];
  const done = {
    kind: "complete",
    text: "ok",
    checkpoint: { private: "never publish" },
  };
  await assert.rejects(
    commit(work, {
      ...done,
      stateChange: {
        baseVersion: 0,
        patch: [...patch, { op: "remove", path: "/absent" }],
      },
    }),
  );
  assert.deepEqual(
    (await get()).threads[0].observable,
    initial.threads[0].observable,
  );
  await commit(work, { ...done, stateChange: { baseVersion: 0, patch } });
  assert.deepEqual((await get()).threads[0].observable.value, {
    "a/b": { x: 1 },
    copy: { y: 1 },
  });
  await session("share", {
    subject: "viewer",
    role: "revoke",
    requestId: "revoke",
  });
  await assert.rejects(get());
  await assert.rejects(
    rt.call(principal("user", "viewer"), "session", "events", {
      sessionId: "s",
      cursor: initial.cursor,
    }),
  );
});

test("a new connection ignores old provisional text, drops expired previews and scopes by session", async () => {
  const { PreviewWindow } =
    await import("../../runtime/server/dist/previews.js");
  let time = 0;
  const w = new PreviewWindow(() => time);
  w.push("t/s", { text: "old" });
  const first = w.read("t/s");
  assert.deepEqual(first.previews, []);
  w.push("t/s2", { text: "hidden", threadId: "a" });
  w.push("t/s", { text: "ok", threadId: "a" });
  w.push("t/s", { text: "private", threadId: "b" });
  assert.deepEqual(
    w.read("t/s", "a", first.previewPosition).previews.map((x) => x.text),
    ["ok"],
  );
  for (let i = 0; i < 800; i++) w.push("hot", { text: String(i) });
  assert.equal(
    w.read("hot", undefined, first.previewPosition).previews.length,
    64,
  );
  assert.equal(
    w.read("t/s", "a", first.previewPosition).previews[0].text,
    "ok",
  );
  time = 3000;
  assert.deepEqual(
    w.read("t/s", undefined, first.previewPosition).previews,
    [],
  );
});

test("the run index is paged at the storage boundary and binds the filter to the cursor", async (t) => {
  const { submit, session, db, control } = await setup(t);
  const ids = [];
  for (let n = 0; n < 32; n++) ids.push(await submit("item" + n));
  const a = await session("runs", { limit: 7 });
  assert.deepEqual(
    a.items.map((v) => v.turnId),
    ids.slice(0, 7),
  );
  await db.transact((tx) =>
    tx.exec(
      "UPDATE agentrt_turns SET payload=? WHERE turn_id=?",
      "invalid",
      ids[0],
    ),
  );
  const b = await session("runs", { limit: 7, cursor: a.cursor });
  assert.deepEqual(
    b.items.map((v) => v.turnId),
    ids.slice(7, 14),
  );
  await assert.rejects(session("runs", { cursor: b.cursor, threadId: "main" }));
  await control(ids[28], "cancel");
  assert.deepEqual(
    (await session("runs", { status: "canceled" })).items.map((v) => v.turnId),
    [ids[28]],
  );
});

test("durable tool stages reuse two hooks and query the original third operation after device loss", async (t) => {
  const { session, submit, claim, commit, advance, execute } = await setup(t, [
    { route: "hands", name: "work", target: "desk", schema: {} },
  ]);
  const turnId = await submit("stages");
  await commit(await claim(), {
    kind: "dispatch",
    calls: [{ name: "work", args: {}, callId: "one" }],
    checkpoint: {},
  });
  const job = (await execute("claim")).job;
  const step = (iteration, index, extra = {}) =>
    execute("stage", {
      sessionId: "s",
      executionId: job.executionId,
      iteration,
      receiptId: randomUUID(),
      name: ["before", "read", "write"][index],
      index,
      input: { key: 1 },
      action: "begin",
      ...extra,
    });
  await assert.rejects(step(1, 2), { code: "CONFLICT" });
  for (let i = 0; i < 2; i++) {
    const r = await step(1, i);
    assert.equal(r.action, "start");
    await step(1, i, {
      action: "complete",
      operationId: r.operationId,
      result: "cached" + i,
    });
  }
  const third = await step(1, 2);
  advance();
  const retry = (await execute("claim")).job;
  assert.equal(retry.action, "recover");
  await assert.rejects(
    step(1, 2, { action: "complete", operationId: third.operationId }),
    { code: "FENCED" },
  );
  for (let i = 0; i < 2; i++)
    assert.equal((await step(2, i)).result, "cached" + i);
  await assert.rejects(step(2, 1, { input: { key: 2 } }), { code: "CONFLICT" });
  const resumed = await step(2, 2);
  assert.equal(resumed.operationId, third.operationId);
  assert.equal(resumed.action, "recover");
  const done = {
    sessionId: "s",
    executionId: job.executionId,
    iteration: 2,
    receiptId: "done",
    status: "succeeded",
  };
  await assert.rejects(execute("observe", done), { code: "CONFLICT" });
  await step(2, 2, {
    operationId: resumed.operationId,
    action: "complete",
    result: "ok",
  });
  await execute("observe", done);
  const graph = await session("graph", { turnId });
  const ops = graph.operations.filter(
    (o) => o.parentOperationId === job.executionId,
  );
  assert.equal(ops.length, 3);
  assert.equal(ops[2].attempts.length, 2);
  assert.equal((await claim()).phase, "apply");
});

test("durable subagent jobs serialize per key, progress in parallel and preserve only authorized detached jobs", async (t) => {
  const { submit, claim, commit, control, session } = await setup(t, [
    {
      name: "assign",
      route: "delegate",
      schema: {},
      persistentDelegate: true,
      allowDetached: true,
    },
  ]);
  const parentId = await submit("group");
  const calls = ["a", "a", "b", "c"].map((agentKey, i) => ({
    callId: "c" + i,
    name: "assign",
    args: { agentKey, task: "t" + i, detached: i === 3 },
  }));
  await commit(await claim(), { kind: "dispatch", checkpoint: {}, calls });
  const jobs = (await session("jobs", { parentId })).items;
  assert.equal(jobs.length, 4);
  assert.equal(jobs[0].threadId, jobs[1].threadId);
  const a = await claim(),
    b = await claim(),
    c = await claim();
  assert.deepEqual([a.input, b.input, c.input], ["t0", "t2", "t3"]);
  assert.equal(await claim(), undefined);
  await commit(a, { kind: "complete", checkpoint: { n: 3 }, text: "first" });
  const next = await claim();
  assert.equal(next.threadId, a.threadId);
  assert.equal(next.checkpoint.n, 3);
  await control(parentId, "cancel");
  assert.equal(
    (await session("turn", { turnId: parentId })).status,
    "canceled",
  );
  assert.equal(
    (await session("turn", { turnId: b.turnId })).status,
    "canceled",
  );
  assert.equal((await session("turn", { turnId: c.turnId })).status, "running");
  await commit(c, { kind: "complete", checkpoint: {}, text: "independent" });
  assert.equal(
    (await session("jobs", { jobId: c.turnId })).items[0].output,
    "independent",
  );
  assert.equal(await claim(), undefined);
});
test("an unapproved detached mode never launches a child", async (t) => {
  const { submit, claim, commit, session } = await setup(t, [
    { name: "assign", schema: {}, route: "delegate" },
  ]);
  await submit("no");
  await commit(await claim(), {
    kind: "dispatch",
    checkpoint: {},
    calls: [
      { callId: "a", name: "assign", args: { task: "a", detached: true } },
    ],
  });
  assert.equal((await session("jobs")).items.length, 0);
  assert.equal((await claim()).outcomes[0].failed, true);
});
test("a bound workspace stays parked across a version mismatch until the configured device reconnects", async (t) => {
  const manifest = "a".repeat(64);
  const { claim, submit, commit, execute, advance } = await setup(t, [
    {
      name: "check",
      route: "hands",
      schema: {},
      target: "desk",
      workspace: "repo",
      manifest,
    },
  ]);
  await submit("work");
  await commit(await claim(), {
    kind: "dispatch",
    checkpoint: {},
    calls: [{ name: "check", callId: "a", args: {} }],
  });
  await execute("heartbeat", {
    tools: ["check"],
    workspace: "repo",
    manifest: "b".repeat(64),
  });
  assert.equal((await execute("claim")).job, undefined);
  advance();
  await execute("heartbeat", { tools: ["check"], workspace: "repo", manifest });
  assert.equal((await execute("claim")).job.name, "check");
});

test("Code Mode validates the entire program before dispatch and resumes by operation receipt", async (t) => {
  const tools = ["lookup", "publish"].map((name) => ({
    name,
    route: "callback",
    approval: name === "publish",
    schema: {},
  }));
  const { submit, commit, claim, control, session, advance } = await setup(
    t,
    tools,
  );
  const id = await submit("script");
  let source =
    'const row = await tools.lookup({query:"q"}); const saved = await tools.publish({id:row.id}); return {saved};';
  const handle = codeMode(() => source, ["lookup", "publish"], 2);
  const first = await claim();
  const run = (fn, w) => fn(w, new AbortController().signal, async () => {});
  for (const s of [
    "while(true){} return null;",
    "const x=await tools.lookup({});return process.env;",
    "return globalThis;",
    "const x=await tools.unregistered({}); return x;",
    "return {constructor:1};",
  ])
    await assert.rejects(
      run(
        codeMode(() => s, ["lookup"]),
        first,
      ),
    );
  await assert.rejects(
    run(
      codeMode(() => source, ["lookup", "publish"], 1),
      first,
    ),
  );
  assert.equal((await session("snapshot")).tools.length, 0);
  await commit(first, await run(handle, first));
  const waiting = async () => (await session("snapshot")).interactions[0];
  await control(id, "respond", {
    interactionId: (await waiting()).interactionId,
    result: { id: 42 },
  });
  const apply = await claim();
  await commit(apply, await run(handle, apply));
  source = 'return "changed";';
  advance();
  const resumed = await claim();
  await commit(resumed, await run(handle, resumed));
  const approval = await waiting();
  assert.deepEqual(approval.args, { id: 42 });
  await control(id, "approve", {
    interactionId: approval.interactionId,
    approved: true,
  });
  await control(id, "respond", {
    interactionId: (await waiting()).interactionId,
    result: "ok",
  });
  const again = await claim();
  const done = (await commit(again, await run(handle, again))).work;
  await commit(done, await run(handle, done));
  const turn = await session("turn", { turnId: id });
  assert.equal(turn.output, '{"saved":"ok"}');
  assert.equal(turn.tools.length, 2);
});

test("delivery retries resume at each subscriber's own durable position after retention", async (t) => {
  const { session, submit, rt } = await setup(t);
  await submit("x");
  const first = await session("consume", { consumer: "index", limit: 1 });
  assert.deepEqual(
    await session("consume", { consumer: "index", limit: 1 }),
    first,
  );
  const ack = {
    consumer: "index",
    cursor: first.cursor,
    previous: first.previous,
  };
  await session("ack", ack);
  assert.equal((await session("ack", ack)).cursor, first.cursor);
  const second = await session("consume", { consumer: "index", limit: 1 });
  assert.notEqual(second.cursor, first.cursor);
  await assert.rejects(session("ack", { ...ack, cursor: second.cursor }), {
    code: "CONFLICT",
  });
  const snapshot = await session("snapshot");
  await rt.call(principal("admin"), "admin", "expire", {
    sessionId: "s",
    before: Number(snapshot.sequence),
  });
  await assert.rejects(session("consume", { consumer: "new" }), {
    code: "RESET_REQUIRED",
  });
  await session("ack", {
    consumer: "new",
    cursor: snapshot.cursor,
    reset: true,
  });
  assert.equal(
    (await session("consume", { consumer: "new" })).events.length,
    0,
  );
});
test("duplicate or stale broker delivery cannot re-lease a task, draining allows active work to finish", async (t) => {
  const { rt, claim, submit, commit } = await setup(t);
  const turnId = await submit("one");
  await submit("two");
  const admin = (op, data) => rt.call(principal("admin"), "admin", op, data);
  const wake = (generation) =>
    rt.call(principal("relay"), "admin", "wake", {
      sessionId: "s",
      turnId,
      generation,
      messageId: "id" + generation,
    });
  const work = await claim();
  assert.equal((await wake(2)).accepted, true);
  assert.equal((await wake(2)).accepted, false);
  assert.equal((await wake(1)).accepted, false);
  assert.equal(await claim("other"), undefined);
  await admin("drain", { subject: "agent", enabled: true });
  await commit(work, { kind: "complete", checkpoint: {}, text: "yes" });
  assert.equal((await wake(3)).accepted, false);
  assert.equal(await claim(), undefined);
  assert.equal((await claim("other")).input, "two");
  const info = await admin("overview", {});
  assert.equal(info.drains[0].subject, "agent");
});
test("compaction removes only frames before a verified baseline", async (t) => {
  const { rt, session, submit, commit, claim, control } = await setup(t);
  const turnId = await submit("long");
  for (let i = 0; i < 8; i++) {
    await control(turnId, "signal", { key: "ping", value: i });
    await commit(await claim(), {
      kind: "wait",
      checkpoint: { i },
      key: "ping",
    });
  }
  const compact = await rt.call(principal("admin"), "admin", "compact", {
    sessionId: "s",
    turnId,
  });
  assert.ok(compact.removed > 0);
  const next = await claim();
  assert.equal(next.checkpoint.signal.value, 7);
  assert.equal((await session("history")).items[0].text, "long");
});
test("credential rotation atomically rejects malformed replacement keys", async () => {
  const { authenticate, replaceCredentials } =
    await import("../../runtime/server/dist/auth.js");
  const old = "old".repeat(9),
    next = "new".repeat(9);
  const access = { tokens: { [old]: actor } };
  const request = (token) =>
    authenticate({ headers: { authorization: "Bearer " + token } }, access);
  assert.throws(() =>
    replaceCredentials(access, {
      tokens: { [next]: actor },
      platformKey: "short",
    }),
  );
  assert.equal(request(old).subject, actor.subject);
  replaceCredentials(access, { tokens: { [next]: actor } });
  assert.throws(() => request(old));
  assert.equal(request(next).tenant, actor.tenant);
});

test("managed snapshots preserve identity, edit revisions, committed input and replies", async (t) => {
  const { session, submit, control, claim, commit } = await setup(t);
  const a = await submit("one"),
    b = await submit("two");
  await control(b, "edit", { expectedInputRevision: 1, input: "edited" });
  await control(a, "signal", { key: "ok", requestId: "notify" });
  await control(a, "withdrawSignal", { signalId: "notify" });
  await assert.rejects(control(a, "withdrawSignal", { signalId: "notify" }));
  await assert.rejects(control(a, "pause", { expectedRevision: 1000 }));
  await commit(await claim(), { kind: "complete", checkpoint: {}, text: "ok" });
  const page = await session("snapshot", { includeMessages: true });
  assert.equal(page.messages[0].messageId, page.turns[0].messageId);
  assert.deepEqual(
    page.messages.map((m) => m.text),
    ["one", "edited", "ok"],
  );
  assert.equal(page.messages[2].role, "assistant");
});

test("version-bound clients preserve old sessions across restart while new Workers serve the new catalog", async (t) => {
  const dir = await mkdtemp(join(tmpdir(), "agentrt-versions-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const handlers = { review: { concurrency: "queue" } };
  const { AgentClient } =
    await import("../../sdk/agent/runtime-ts/dist/index.js");
  const fixture = await setup(t, [], {
    file: join(dir, "state.db"),
    handlers,
    instructions: "original",
  });
  const client = new AgentClient("http://localhost", "test");
  let rt = fixture.rt;
  client.transport.rpc = (group, op, data) => rt.call(actor, group, op, data);
  const original = client.forAgent({ id: "default", version: "v1", handlers });
  const old = await original.createSession({ sessionId: "old" });
  rt = await fixture.restart({ version: "v2", instructions: "updated" });
  await assert.rejects(original.createSession({ sessionId: "new" }), {
    code: "CONFLICT",
  });
  const next = client.forAgent({ id: "default", version: "v2", handlers });
  const current = await next.createSession({ sessionId: "new" });
  await assert.rejects(next.open(old.sessionId).submit("wrong"), {
    code: "CONFLICT",
  });
  const a = await original
    .open("old")
    .submit("old input", { handler: "review" });
  const b = await current.submit("new input", { handler: "review" });
  for (const [version, turnId, instructions] of [
    ["v2", b.turnId, "updated"],
    ["v1", a.turnId, "original"],
  ]) {
    const worker = {
      ...principal("worker", version),
      definitionVersions: [version],
    };
    const { work } = await rt.call(worker, "worker", "claim", {
      harness: "probe",
      stateVersion: "1",
    });
    assert.equal(work.turnId, turnId);
    assert.equal(work.handler, "review");
    assert.equal(work.definition.instructions, instructions);
    await rt.call(worker, "worker", "commit", {
      ...work,
      kind: "complete",
      text: version,
      commitId: randomUUID(),
    });
  }
});

test("direct program replays a prior activity, timer, control and inference without issuing them twice", async (t) => {
  const tools = [
    { name: "lookup", schema: {}, route: "callback", activity: true },
  ];
  const dir = await mkdtemp(join(tmpdir(), "agentrt-program-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const { submit, claim, commit, control, advance, session, restart } =
    await setup(t, tools, { file: join(dir, "run.db") });
  const turnId = await submit("hello");
  let models = 0;
  const program = (key = "lookup") =>
    defineProgram({
      definition: { ...definition, tools },
      decode: (data) => data,
      *run(ctx) {
        ctx.state.visits = (ctx.state.visits ?? 0) + 1;
        ctx.publish({ op: "add", path: "/progress", value: "started" });
        const x = yield* ctx.activity("lookup", "lookup", {
          key,
          value: ctx.input,
          controls: ctx.controls.length,
        });
        yield* ctx.sleep("rest", 1000);
        const s = yield* ctx.wait("released", "rest", 2000);
        const { decision, outcomes } = yield* ctx.infer("reply", {
          text: x.result,
          release: s.value,
        });
        ctx.publish({ op: "replace", path: "/progress", value: "done" });
        return [ctx.state.visits, decision.text, outcomes[0].result].join(" ");
      },
      model(ctx) {
        models++;
        assert.deepEqual(ctx.work.modelInput, {
          text: "value",
          release: "signal",
        });
        return ctx.respond("answer", [
          { callId: "check", name: "lookup", args: {} },
        ]);
      },
    });
  const run = async (w, agent = program()) =>
    commit(
      w,
      await agent.handle(w, new AbortController().signal, async () => {}),
    );
  const respond = async (result) => {
    const pending = (await session("snapshot")).interactions[0];
    await control(turnId, "respond", {
      interactionId: pending.interactionId,
      result,
    });
  };
  await run(await claim());
  await respond("value");
  const apply = await claim();
  advance();
  const replacement = await claim();
  assert.deepEqual(replacement.outcomes, apply.outcomes);
  const a = await run(replacement);
  assert.equal(a.work.program.frames.length, 1);
  assert.equal((await run(a.work, program("different"))).status, "interrupted");
  assert.equal((await session("turn", { turnId })).reason, "program_changed");
  await control(turnId, "resume");
  const ready = await claim();
  await run(ready);
  await control(turnId, "signal", { key: "rest", value: "signal" });
  await control(turnId, "steer", { input: "later" });
  assert.equal(await claim(), undefined);
  await restart();
  advance();
  const next = await claim();
  assert.equal(next.program.frames[1].result.timeout, true);
  assert.equal(next.controls[0].input, "later");
  await run(next);
  const after = await claim();
  assert.equal(after.program.frames[2].controls[0].input, "later");
  assert.equal(after.program.frames[2].result.value, "signal");
  const { work: model } = await run(after);
  assert.equal(model.program, undefined);
  assert.equal(model.phase, "model");
  await run(model);
  await respond("verified");
  const done = (await run(await claim())).work;
  advance();
  const again = await claim();
  assert.deepEqual(again.program, done.program);
  assert.equal((await run(again)).status, "succeeded");
  const graph = await session("graph", { turnId });
  assert.equal(graph.output, "1 answer verified");
  assert.deepEqual((await session("snapshot")).threads[0].observable, {
    version: 2,
    value: { progress: "done" },
  });
  assert.equal(
    (await session("events")).events.filter((e) => e.type === "state.patch")
      .length,
    2,
  );
  assert.equal(models, 1);
  assert.equal(graph.operations.length, 5);
  assert.equal(graph.operations.filter((x) => x.kind === "activity").length, 2);
  assert.equal((await session("usage", { turnId })).modelAttempts, 1);
  await submit("new");
  const fresh = await claim();
  assert.equal(fresh.program, undefined);
  assert.equal(fresh.appState.visits, 1);
});

test("direct program reuses parallel results in declaration order and refuses truncated code", async (t) => {
  const tools = [{ name: "lookup", schema: {}, route: "callback" }];
  const { submit, claim, commit, control, session } = await setup(t, tools);
  const turnId = await submit("parallel");
  const run = async (w, skip = false) => {
    const { handle } = defineProgram({
      definition: { ...definition, tools },
      decode: (s) => s,
      *run(ctx) {
        if (skip) return "bypass";
        const out = yield* ctx.parallel("batch", [
          { name: "lookup", args: { x: 1 } },
          { name: "lookup", args: { x: 1 } },
        ]);
        return out.map((x) => x.result).join(" ");
      },
    });
    return commit(
      w,
      await handle(w, new AbortController().signal, async () => {}),
    );
  };
  await run(await claim());
  const items = (await session("snapshot")).interactions;
  assert.equal(items.length, 2);
  for (const item of items.reverse())
    await control(turnId, "respond", {
      interactionId: item.interactionId,
      result: item.callId,
    });
  const ready = (await run(await claim())).work;
  assert.equal((await run(ready, true)).status, "interrupted");
  await control(turnId, "resume");
  await run(await claim());
  assert.equal(
    (await session("turn", { turnId })).output,
    "program.0.0 program.0.1",
  );
});

test("direct program waits count against the step budget", async (t) => {
  const { claim, submit, commit, advance, session } = await setup(t, [], {
    maxSteps: 1,
  });
  const { handle } = defineProgram({
    definition: { ...definition, maxSteps: 1 },
    decode: (s) => s,
    *run(ctx) {
      yield* ctx.sleep("one", 1);
      yield* ctx.sleep("two", 1);
      return "never";
    },
  });
  const turnId = await submit("limit");
  for (const expected of ["waiting", "failed"]) {
    const w = await claim();
    const ack = await commit(
      w,
      await handle(w, new AbortController().signal, () => {}),
    );
    assert.equal(ack.status, expected);
    advance();
  }
  const graph = await session("graph", { turnId });
  assert.equal(graph.operations.length, 1);
  assert.equal(graph.output, "Step limit exceeded");
});

test("direct program prompt uses the configured TypeScript model and waits for a durable decision", async (t) => {
  const { claim, submit, commit, session, advance } = await setup(t, [], {
    model: "test-model",
    instructions: "frozen",
  });
  const { handle } = defineProgram({
    definition: { ...definition, model: "test-model", instructions: "frozen" },
    decode: (s) => s,
    adapter: typescriptAdapter({
      baseURL: "http://in-memory",
      model: "fallback",
      apiKey: "fixture",
      stream: false,
    }),
    *run(ctx) {
      const reply = yield* ctx.generate("summarize", ctx.input);
      return reply.decision.text + "!";
    },
  });
  let calls = 0;
  t.mock.method(globalThis, "fetch", async (url, options) => {
    calls++;
    const body = JSON.parse(options.body);
    assert.equal(body.model, "test-model");
    assert.equal(body.programPrompt, undefined);
    assert.deepEqual(body.messages, [
      { role: "system", content: "frozen" },
      { role: "user", content: "draft" },
    ]);
    return Response.json({
      choices: [{ finish_reason: "stop", message: { content: "summary" } }],
    });
  });
  const turnId = await submit("draft");
  const step = (w) => handle(w, new AbortController().signal, async () => {});
  const ready = await claim();
  const model = (await commit(ready, await step(ready))).work;
  const response = await step(model);
  await commit(model, { ...response, kind: "response" });
  advance();
  const decide = await claim();
  assert.equal(decide.phase, "decide");
  const done = (await commit(decide, { kind: "decision" })).work;
  await commit(done, await step(done));
  assert.equal((await session("turn", { turnId })).output, "summary!");
  assert.equal(calls, 1);
});
test("local batch receipts preserve confirmed and unstarted siblings after a crash", async (t) => {
  const s = await setup(t, [{ name: "write", route: "local", schema: {} }]);
  const turnId = await s.submit("three");
  await s.commit(await s.claim(), {
    kind: "dispatch",
    checkpoint: {},
    calls: ["one", "two", "three"].map((callId) => ({
      callId,
      name: "write",
      args: {},
    })),
  });
  const report = (work, result) =>
    s.commit(work, {
      kind: "local",
      results: [{ executionId: work.locals[0].executionId, result }],
    });
  const first = await s.claim();
  assert.deepEqual(
    first.locals.map((x) => x.callId),
    ["one"],
  );
  await report(first, "saved");
  const second = await s.claim();
  assert.equal(second.locals[0].callId, "two");
  s.advance();
  assert.equal(await s.claim("replacement"), null);
  const waiting = await s.session("turn", { turnId });
  assert.equal(waiting.reason, "reconcile");
  assert.deepEqual(
    waiting.tools.map((x) => x.status),
    ["succeeded", "unknown", "pending"],
  );
  await assert.rejects(report(second, "late"), { code: "FENCED" });
  await s.rt.call(principal("admin"), "admin", "reconcile", {
    sessionId: "s",
    executionId: second.locals[0].executionId,
    requestId: "verify",
    status: "succeeded",
    result: "verified",
    evidence: "external-receipt",
  });
  const third = await s.claim();
  assert.deepEqual(
    third.locals.map((x) => x.callId),
    ["three"],
  );
  await report(third, "final");
  const apply = await s.claim();
  assert.deepEqual(
    apply.outcomes.map((x) => x.result),
    ["saved", "verified", "final"],
  );
  assert.equal((await s.session("usage", { turnId })).toolAttempts, 3);
});

test("local retry keeps the execution key and retries only to the declared limit", async (t) => {
  const s = await setup(t, [
    {
      name: "write",
      route: "local",
      schema: {},
      idempotent: true,
      maxAttempts: 2,
    },
  ]);
  const turnId = await s.submit("retry");
  await s.commit(await s.claim(), {
    kind: "dispatch",
    checkpoint: {},
    calls: [
      { callId: "one", name: "write", args: { executionId: "argument" } },
    ],
  });
  const attempts = [];
  const handler = typescriptAdapter(
    { model: "mock" },
    {
      write: async (args, ctx) => {
        assert.equal(args.executionId, "argument");
        assert.notEqual(ctx.executionId, args.executionId);
        assert.equal(ctx.turnId, turnId);
        attempts.push(ctx);
        throw Error("lost");
      },
    },
  );
  for (let i = 0; i < 2; i++) {
    const w = await s.claim();
    await assert.rejects(
      handler(w, new AbortController().signal, async () => {}),
      /lost/,
    );
    await s.commit(w, { kind: "fail", retry: true, reason: "lost" });
    if (!i) {
      const g = await s.session("graph", { turnId });
      assert.equal(g.operations[0].toolRecovery.state, "retrying");
      assert.equal(g.operations[0].status, "scheduled");
      assert.equal(g.operations[0].attempts[0].status, "failed");
      assert.deepEqual(g.tools[0].toolRecovery, g.operations[0].toolRecovery);
    }
    assert.equal(await s.claim(), undefined);
    s.advance();
  }
  assert.equal(await s.claim(), undefined);
  assert.equal(attempts[0].executionId, attempts[1].executionId);
  assert.ok(attempts[0].attemptId);
  assert.notEqual(attempts[0].attemptId, attempts[1].attemptId);
  const view = await s.session("graph", { turnId });
  assert.equal(view.reason, "reconcile");
  assert.equal(view.tools[0].status, "unknown");
  assert.equal(view.operations[0].attempts.length, 2);
});

test("canceling local work leaves only the issued call for reconciliation", async (t) => {
  const s = await setup(t, [{ name: "write", route: "local", schema: {} }]);
  const turnId = await s.submit("cancel");
  await s.commit(await s.claim(), {
    kind: "dispatch",
    checkpoint: {},
    calls: ["one", "two"].map((callId) => ({
      callId,
      name: "write",
      args: {},
    })),
  });
  const w = await s.claim();
  await s.control(turnId, "cancel");
  const pending = await s.session("turn", { turnId });
  assert.equal(pending.status, "canceling");
  assert.deepEqual(
    pending.tools.map((x) => x.status),
    ["unknown", "canceled"],
  );
  await s.rt.call(principal("admin"), "admin", "reconcile", {
    sessionId: "s",
    executionId: w.locals[0].executionId,
    requestId: "verify",
    status: "canceled",
    evidence: "provider cancel",
  });
  assert.equal((await s.session("turn", { turnId })).status, "canceled");
});

async function remoteOperation(t, push = false) {
  const s = await setup(t, [
    {
      name: "long",
      route: "hands",
      target: "desk",
      schema: {},
      idempotent: true,
      ...(push && { completionSubject: "provider" }),
    },
  ]);
  const turnId = await s.submit("long");
  await s.commit(await s.claim(), {
    kind: "dispatch",
    checkpoint: {},
    calls: [{ callId: "call", name: "long", args: {} }],
  });
  const next = async () => (await s.execute("claim")).job;
  const save = async (job, status, data = {}) => {
    const packet = {
      sessionId: job.sessionId,
      executionId: job.executionId,
      iteration: job.iteration,
      status,
      receiptId: randomUUID(),
      ...data,
    };
    const receipt = await s.execute("observe", packet);
    assert.deepEqual(await s.execute("observe", packet), receipt);
    return receipt;
  };
  return { ...s, next, save, turnId };
}

test("remote progress resets the unavailable budget without resetting the job identity", async (t) => {
  const s = await remoteOperation(t);
  const first = await s.next();
  await s.save(first, "running", { handle: "external" });
  for (const status of [
    ...Array(7).fill("running"),
    ...Array(4).fill("unavailable"),
    "running",
    ...Array(4).fill("unavailable"),
  ]) {
    s.advance();
    const job = await s.next();
    assert.equal(job.action, "recover");
    assert.equal(job.handle, "external");
    assert.equal(job.executionId, first.executionId);
    assert.equal((await s.save(job, status)).status, "running");
    const graph = await s.session("graph", { turnId: s.turnId });
    const recovery = graph.tools[0].toolRecovery;
    assert.deepEqual(graph.operations[0].toolRecovery, recovery);
    if (status === "unavailable") {
      assert.equal(recovery.state, "checking");
      assert.ok(recovery.retryAt);
    } else assert.equal(recovery, undefined);
  }
  const events = (await s.session("events", {})).events;
  assert.equal(
    events.filter((e) => e.type === "tool.observation_resumed").length,
    1,
  );
  s.advance();
  const last = await s.next();
  assert.equal(
    (await s.save(last, "succeeded", { result: "verified" })).status,
    "succeeded",
  );
  const applied = await s.claim();
  assert.equal(applied.outcomes[0].result, "verified");
  assert.equal(applied.outcomes[0].executionId, first.executionId);
});

test("remote observation defers only repeated missing responses to reconciliation", async (t) => {
  const s = await remoteOperation(t);
  for (let i = 0; i < 5; i++) {
    const job = await s.next();
    await s.save(job, "unavailable");
    s.advance();
  }
  assert.equal(await s.next(), undefined);
  const graph = await s.session("graph", { turnId: s.turnId });
  assert.equal(graph.reason, "reconcile");
  assert.equal(graph.operations[0].toolRecovery.state, "verification_required");
  assert.deepEqual(
    graph.operations[0].toolRecovery,
    graph.tools[0].toolRecovery,
  );
  assert.equal(JSON.stringify(graph.operations).includes("handle"), false);
});

test("remote restart requires a fresh grant without blocking lookup of an existing result", async (t) => {
  const s = await remoteOperation(t);
  const job = await s.next();
  const check = () =>
    s.execute("renew", {
      sessionId: job.sessionId,
      executionId: job.executionId,
      iteration: job.iteration,
      admit: true,
    });
  assert.equal((await check()).admission, "allowed");
  await s.control(s.turnId, "pause");
  assert.equal((await check()).admission, "deferred");
  await s.control(s.turnId, "resume");
  assert.equal((await check()).admission, "allowed");
  await s.rt.call(principal("admin"), "admin", "access", {
    subject: actor.subject,
    enabled: false,
    revision: 1,
  });
  assert.equal((await check()).admission, "denied");
  const receipt = await s.save(job, "succeeded", { result: "receipt" });
  assert.equal(receipt.status, "succeeded");
  assert.equal(await s.claim(), undefined);
});

test("remote cancellation cannot be delayed by the old worker heartbeat or late progress", async (t) => {
  const s = await remoteOperation(t);
  const job = await s.next();
  await s.control(s.turnId, "cancel");
  const ack = await s.execute("renew", {
    sessionId: job.sessionId,
    executionId: job.executionId,
    iteration: job.iteration,
    admit: true,
  });
  assert.equal(ack.cancel, true);
  assert.equal(ack.admission, "denied");
  await s.save(job, "running", { retryAfter: 3600000, handle: "external" });
  const cancel = await s.next();
  assert.equal(cancel.action, "cancel");
  assert.equal(cancel.handle, "external");
  await s.save(cancel, "canceled");
  assert.equal(
    (await s.session("turn", { turnId: s.turnId })).status,
    "canceled",
  );
});

test("job completion resumes the original Turn without a live provider lease and fences a racing poll", async (t) => {
  const s = await remoteOperation(t, true);
  const job = await s.next();
  const p = { ...principal("completion", "provider"), target: "desk" };
  const envelope = {
    sessionId: job.sessionId,
    executionId: job.executionId,
    handle: "external",
    status: "succeeded",
    result: { answer: 9 },
    receiptId: "delivery",
  };
  const complete = (data = {}, actor = p) =>
    s.rt.call(actor, "execution", "complete", { ...envelope, ...data });
  await assert.rejects(complete(), { code: "CONFLICT" });
  await s.save(job, "running", { handle: "external", retryAfter: 1000 });
  await assert.rejects(s.rt.call(p, "execution", "claim", {}), {
    code: "FORBIDDEN",
  });
  await assert.rejects(
    s.rt.call(p, "session", "snapshot", { sessionId: "s" }),
    { code: "FORBIDDEN" },
  );
  for (const identity of [
    { subject: "other" },
    { target: "other" },
    { owner: "other" },
    { kind: "hands" },
  ])
    await assert.rejects(complete({}, { ...p, ...identity }), {
      code: "FORBIDDEN",
    });
  await assert.rejects(complete({ handle: "unrelated" }), { code: "CONFLICT" });
  s.advance();
  const poll = await s.next();
  const receipt = await complete();
  assert.equal(receipt.status, "succeeded");
  assert.deepEqual(await complete(), receipt);
  assert.deepEqual(await complete({ receiptId: "redelivery" }), receipt);
  await assert.rejects(
    complete({ result: { answer: 10 }, receiptId: "other" }),
    { code: "CONFLICT" },
  );
  await assert.rejects(s.save(poll, "running"), { code: "FENCED" });
  const w = await s.claim("replacement");
  assert.equal(w.turnId, s.turnId);
  assert.deepEqual(
    w.outcomes.map((o) => o.resultId),
    [receipt.resultId],
  );
  assert.equal(w.outcomes[0].result.answer, 9);
  const ready = (
    await s.commit(
      w,
      { kind: "apply", resultIds: [receipt.resultId], checkpoint: {} },
      "replacement",
    )
  ).work;
  await s.commit(
    ready,
    { kind: "complete", text: "done", checkpoint: {} },
    "replacement",
  );
  assert.deepEqual(await complete(), receipt);
  const events = (await s.session("events")).events;
  for (const type of ["tool.succeeded", "tool.applied", "turn.succeeded"])
    assert.equal(events.filter((e) => e.type === type).length, 1);
});

test("job completion converges with a final polling receipt and cannot bypass cancellation", async (t) => {
  for (const canceled of [false, true]) {
    const s = await remoteOperation(t, true);
    const job = await s.next();
    await s.save(job, "running", { handle: "accepted" });
    const data = {
      sessionId: "s",
      executionId: job.executionId,
      status: "succeeded",
      result: 42,
      receiptId: "r",
      handle: "accepted",
    };
    let prior;
    if (canceled) await s.control(s.turnId, "cancel");
    else {
      s.advance();
      prior = await s.save(await s.next(), "succeeded", { result: 42 });
    }
    const receipt = await s.rt.call(
      { ...principal("completion", "provider"), target: "desk" },
      "execution",
      "complete",
      data,
    );
    if (canceled) {
      assert.equal(
        (await s.session("turn", { turnId: s.turnId })).status,
        "canceled",
      );
      assert.equal(await s.claim(), undefined);
    } else assert.deepEqual(receipt, prior);
  }
});

test("job completion is disabled unless explicitly enabled on the tool", async (t) => {
  const s = await remoteOperation(t);
  const job = await s.next();
  await s.save(job, "running", { handle: "accepted" });
  await assert.rejects(
    s.rt.call(
      { ...principal("completion", "provider"), target: "desk" },
      "execution",
      "complete",
      {
        sessionId: "s",
        executionId: job.executionId,
        status: "succeeded",
        result: 42,
        receiptId: "r",
        handle: "accepted",
      },
    ),
    { code: "FORBIDDEN" },
  );
});

test("explicit restore and fork copy the public projection with independent monotone versions", async (t) => {
  const s = await setup(t);
  const write = async (value, baseVersion, threadId = "main") => {
    await s.submit(value, threadId);
    await s.commit(await s.claim(), {
      kind: "complete",
      text: value,
      checkpoint: { privateValue: "secret" },
      appState: { value },
      stateChange: {
        baseVersion,
        patch: [{ op: "add", path: "/progress", value }],
      },
    });
  };
  await write("first", 0);
  const position = (await s.session("checkpoints")).headPosition;
  await write("second", 1);
  const expectedPosition = (await s.session("checkpoints")).headPosition;
  await s.session("fork", { threadId: "branch", requestId: "fork", position });
  const restore = { requestId: "restore", position, expectedPosition };
  const receipt = await s.session("restore", restore);
  assert.deepEqual(await s.session("restore", restore), receipt);
  const states = async () =>
    Object.fromEntries(
      (await s.session("snapshot")).threads.map((x) => [
        x.threadId,
        x.observable,
      ]),
    );
  assert.deepEqual(await states(), {
    main: { version: 3, value: { progress: "first" } },
    branch: { version: 1, value: { progress: "first" } },
  });
  await write("independent", 1, "branch");
  const events = (await s.session("events")).events;
  const state = {
    main: { version: 0, value: {} },
    branch: { version: 0, value: {} },
  };
  for (const e of events.filter((event) => event.type === "state.patch")) {
    state[e.threadId] = applyStateChange(state[e.threadId], e.data);
    assert.equal(JSON.stringify(e).includes("secret"), false);
  }
  assert.deepEqual(await states(), state);
  assert.equal(state.main.value.progress, "first");
  assert.equal(state.branch.value.progress, "independent");
});

test("model call IDs can recur on later steps but never twice in the same batch", async (t) => {
  const s = await setup(t, [{ name: "read", route: "callback", schema: {} }]);
  const turnId = await s.submit("twice");
  const call = { name: "read", callId: "same", args: {} };
  const ids = new Set();
  let work = await s.claim();
  for (const result of ["one", "two"]) {
    const model = (await s.commit(work, { kind: "prepare", checkpoint: {} }))
      .work;
    const decide = (calls) =>
      s.commit(model, {
        kind: "decision",
        decision: { text: "", calls },
        checkpoint: {},
      });
    await assert.rejects(decide([call, call]), { code: "CONFLICT" });
    await decide([call]);
    const [item] = (await s.session("snapshot")).interactions;
    ids.add(item.executionId);
    await s.control(turnId, "respond", {
      interactionId: item.interactionId,
      result,
    });
    const next = await s.claim();
    assert.equal(next.outcomes[0].result, result);
    assert.equal(next.outcomes[0].callId, "same");
    work = (
      await s.commit(next, {
        kind: "apply",
        resultIds: [next.outcomes[0].resultId],
        checkpoint: {},
      })
    ).work;
  }
  assert.equal(ids.size, 2);
});

test("a missing replay receipt suspends only its own program and never dispatches another effect", async (t) => {
  const s = await setup(t, [{ name: "write", schema: {}, route: "callback" }]);
  const turnId = await s.submit("program");
  await s.commit(await s.claim(), {
    kind: "dispatch",
    checkpoint: {},
    programStep: { label: "action", index: 0 },
    calls: [{ name: "write", callId: "c", args: {} }],
  });
  const [item] = (await s.session("snapshot")).interactions;
  await s.control(turnId, "respond", {
    interactionId: item.interactionId,
    result: "ok",
  });
  const apply = await s.claim();
  const committed = await s.commit(apply, {
    kind: "apply",
    checkpoint: {},
    resultIds: apply.outcomes.map((x) => x.resultId),
  });
  assert.equal(committed.work.program.frames.length, 1);
  const filter = " WHERE turn_id=? AND op_id=?";
  const query = (tx) =>
    tx.one(
      "SELECT payload FROM agentrt_operations" + filter,
      turnId,
      item.executionId,
    );
  const set = (payload) =>
    s.db.transact((tx) =>
      tx.exec(
        "UPDATE agentrt_operations SET payload=?" + filter,
        payload,
        turnId,
        item.executionId,
      ),
    );
  const row = await s.db.transact(query);
  await set("{}");
  s.advance();
  assert.ok(!(await s.claim()));
  assert.equal(
    (await s.session("turn", { turnId })).reason,
    "program_history_invalid",
  );
  assert.equal(await s.claim(), undefined);
  await set(row.payload);
  await s.control(turnId, "resume");
  assert.deepEqual((await s.claim()).program, committed.work.program);
  const events = (await s.session("events")).events;
  assert.equal(events.filter((e) => e.type === "tool.dispatched").length, 1);
});

for (const timing of ["early", "normal", "afterTimeout"])
  test(`Managed Hands push is admitted, idempotent and fenced (${timing})`, async (t) => {
    const early = timing === "early";
    const { rt, submit, claim, commit, advance } = await setup(
      t,
      [{ route: "hands", name: "work", schema: {}, target: "desk" }],
      { dispatch: { harness: "probe", target: "desk" } },
    );
    const turnId = await submit("long");
    const w = (await commit(await claim(), { kind: "prepare", checkpoint: {} }))
      .work;
    const decision = {
      text: "",
      calls: [{ name: "work", args: {}, callId: "c" }],
    };
    await commit(w, { kind: "decision", decision, checkpoint: { decision } });
    const poll = async () =>
      (await rt.call(principal("relay"), "admin", "poll")).items;
    const hands = {
      ...principal("hands", "device"),
      target: "desk",
      dispatch: "rocketmq",
    };
    await rt.call(hands, "execution", "presence", {
      instanceId: "hands",
      version: "1",
      capacity: 4,
    });
    const { job } = await rt.call(hands, "execution", "claim", {
      ...(await poll())[0].hint,
      instanceId: "hands",
    });
    const { sessionId, executionId, iteration } = job;
    const data = {
      sessionId,
      executionId,
      handle: executionId,
      receiptId: "reply",
      status: "succeeded",
      result: "ok",
    };
    const push = (actor = hands, payload = data) =>
      rt.call(actor, "execution", "complete", payload);
    await assert.rejects(push(), { code: "FORBIDDEN" });
    await rt.call(hands, "execution", "renew", {
      sessionId,
      executionId,
      iteration,
      admit: true,
    });
    await assert.rejects(push({ ...hands, subject: "other" }), {
      code: "FORBIDDEN",
    });
    await assert.rejects(push(hands, { ...data, handle: "other" }));
    const running = () =>
      rt.call(hands, "execution", "observe", {
        sessionId,
        executionId,
        iteration,
        receiptId: "accept",
        status: "running",
        handle: executionId,
        retryAfter: 30000,
      });
    if (!early) {
      await running();
      advance();
      assert.equal((await poll()).length, 0);
      const diag = await rt.call(principal("admin"), "admin", "diagnostics", {
        sessionId,
        turnId,
      });
      assert.equal(diag.reason, "tool");
      if (timing === "afterTimeout") {
        for (let i = 0; i < 15; i++) advance();
        await rt.call(hands, "execution", "presence", {
          instanceId: "replacement",
          version: "1",
          capacity: 4,
        });
        const items = await poll();
        assert.equal(items.length, 1);
        const resumed = await rt.call(hands, "execution", "claim", {
          ...items[0].hint,
          instanceId: "replacement",
        });
        assert.equal(resumed.job.action, "recover");
        assert.equal(resumed.job.executionId, executionId);
        assert.ok(resumed.job.iteration > iteration);
      }
    }
    const result = await push();
    if (early) await assert.rejects(running(), { code: "FENCED" });
    assert.deepEqual(await push(), result);
    await assert.rejects(
      push(hands, { ...data, receiptId: "other", result: "changed" }),
    );
    const ready = await poll();
    assert.equal(ready.length, 1);
    assert.equal(ready[0].hint.turnId, turnId);
    assert.equal(ready[0].hint.type, "turn-ready");
  });

test("MQ dispatch is directed, fenced and redelivered at lease expiry, with FIFO promotion", async (t) => {
  const { rt, submit, commit, control, advance, session } = await setup(
    t,
    [{ route: "hands", name: "work", schema: {}, target: "desk" }],
    { dispatch: { harness: "probe", target: "desk" } },
  );
  const relay = principal("relay");
  const worker = { ...principal("worker", "agent"), dispatch: "rocketmq" };
  const hands = {
    ...principal("hands", "device"),
    target: "desk",
    dispatch: "rocketmq",
  };
  const take = async (type) => {
    const { items } = await rt.call(relay, "admin", "poll");
    assert.deepEqual(
      items.map((i) => i.hint.type),
      [type],
    );
    const { receipt, hint } = items[0];
    return {
      hint,
      ack: () =>
        rt.call(relay, "admin", "ack", { receipt, messageId: hint.messageId }),
    };
  };
  const claim = (hint, instanceId = "one") =>
    rt.call(worker, "worker", "claim", {
      ...hint,
      instanceId,
      harness: "probe",
      stateVersion: "1",
    });
  for (const instanceId of ["one", "two"])
    await rt.call(worker, "worker", "presence", {
      instanceId,
      version: "1",
      harness: "probe",
      stateVersion: "1",
      capacity: 2,
    });
  await rt.call(hands, "execution", "presence", {
    instanceId: "hands",
    version: "1",
    capacity: 4,
  });
  const tool = (hint) =>
    rt.call(hands, "execution", "claim", { ...hint, instanceId: "hands" });
  const first = await submit("tool");
  const second = await submit("next");
  await assert.rejects(claim({}), /dispatch required/);
  await assert.rejects(tool({}), /dispatch required/);
  const initial = await take("turn-ready");
  assert.equal(initial.hint.turnId, first);
  assert.equal(
    (await claim({ ...initial.hint, turnId: second })).work,
    undefined,
  );
  const original = (await claim(initial.hint)).work;
  await initial.ack();
  await control(first, "steer", { input: "adjust" });
  const signal = await take("turn-owner");
  assert.equal(signal.hint.instanceId, "one");
  assert.equal(signal.hint.runId, original.runId);
  await signal.ack();
  assert.equal(
    (
      await rt.call(worker, "worker", "confirmSignal", {
        ...signal.hint,
        instanceId: "stale",
      })
    ).received,
    false,
  );
  assert.equal(
    (await rt.call(worker, "worker", "confirmSignal", signal.hint)).received,
    true,
  );
  assert.equal(
    (await rt.call(worker, "worker", "confirmSignal", signal.hint)).received,
    false,
  );
  advance();
  assert.equal((await claim(initial.hint)).work, undefined);
  const retry = await take("turn-ready");
  await retry.ack();
  const replacement = (await claim(retry.hint, "two")).work;
  assert.ok(replacement.epoch > original.epoch);
  await assert.rejects(commit(original, { kind: "prepare", checkpoint: {} }), {
    code: "FENCED",
  });
  const w = (await commit(replacement, { kind: "prepare", checkpoint: {} }))
    .work;
  const decision = {
    text: "",
    calls: [{ name: "work", args: {}, callId: "c" }],
  };
  await commit(w, { kind: "decision", decision, checkpoint: { decision } });
  const command = await take("hands-commands");
  const job = (await tool(command.hint)).job;
  assert.equal(job.action, "start");
  await control(first, "cancel");
  assert.equal((await tool(command.hint)).job, undefined);
  const cancel = await take("hands-controls");
  const canceled = (await tool(cancel.hint)).job;
  assert.equal(canceled.action, "cancel");
  assert.equal(canceled.executionId, job.executionId);
  const receipt = {
    sessionId: "s",
    executionId: job.executionId,
    iteration: canceled.iteration,
    status: "canceled",
    receiptId: "cancel-ack",
  };
  await rt.call(hands, "execution", "observe", receipt);
  await rt.call(hands, "execution", "observe", receipt);
  assert.equal((await session("turn", { turnId: first })).status, "canceled");
  assert.equal((await take("turn-ready")).hint.turnId, second);
});

test("owner controls outrank ready work and remain armed until receipt or lease expiry", async (t) => {
  const { rt, submit, control, advance, session } = await setup(t, [], {
    dispatch: { harness: "probe", target: "desk" },
  });
  const relay = principal("relay");
  const actor = { ...principal("worker", "agent"), dispatch: "rocketmq" };
  const poll = async () =>
    (await rt.call(relay, "admin", "poll", { limit: 1 })).items;
  await rt.call(actor, "worker", "presence", {
    instanceId: "one",
    version: "1",
    harness: "probe",
    stateVersion: "1",
    capacity: 2,
  });
  const turnId = await submit("one");
  await rt.call(actor, "worker", "claim", {
    ...(await poll())[0].hint,
    instanceId: "one",
    harness: "probe",
    stateVersion: "1",
  });
  await session("openThread", { threadId: "other", requestId: randomUUID() });
  await submit("two", "other");
  await control(turnId, "steer", { input: "abc" });
  const [signal] = await poll();
  assert.equal(signal.hint.type, "turn-owner");
  const ack = await rt.call(relay, "admin", "ack", {
    messageId: signal.hint.messageId,
    receipt: signal.receipt,
  });
  assert.equal(ack.removed, false);
  assert.equal((await poll())[0].hint.type, "turn-ready");
  await control(turnId, "pause");
  const [pause] = await poll();
  assert.equal(pause.hint.action, "pause");
  assert.equal(
    (await rt.call(actor, "worker", "confirmSignal", signal.hint)).received,
    false,
  );
  advance();
  assert.equal(
    (await rt.call(actor, "worker", "confirmSignal", pause.hint)).received,
    false,
  );
});

test("Worker registry fences offline and incompatible replicas, preserves live leases on drain", async (t) => {
  const { rt, submit, advance } = await setup(t, [], {
    dispatch: { harness: "probe", target: "desk" },
    metadata: { harnessVersion: "2" },
  });
  const worker = { ...principal("worker", "pool"), dispatch: "rocketmq" };
  const admin = principal("admin");
  const profile = { harness: "probe", stateVersion: "1", capacity: 1 };
  const presence = (instanceId, version = "2", offline = false) =>
    rt.call(worker, "worker", "presence", {
      ...profile,
      instanceId,
      version,
      offline,
    });
  const list = async () => (await rt.call(admin, "admin", "workers")).instances;
  const turnId = await submit("test");
  const poll = async () =>
    (await rt.call(principal("relay"), "admin", "poll")).items[0].hint;
  const hint = await poll();
  const claim = (instanceId, msg = hint) =>
    rt.call(worker, "worker", "claim", { ...profile, ...msg, instanceId });
  assert.ok((await claim("one")).unavailable);
  await presence("old", "1");
  assert.ok((await claim("old")).incompatible);
  await presence("one");
  await presence("two");
  const { work } = await claim("one");
  assert.equal(work.turnId, turnId);
  assert.ok((await claim("one")).unavailable);
  await rt.call(admin, "admin", "drain", {
    subject: "pool",
    instanceId: "one",
    enabled: true,
  });
  assert.ok((await presence("one")).draining);
  assert.ok((await rt.call(worker, "worker", "renew", work)).deadline);
  const rows = await list();
  assert.equal(rows.find((x) => x.instanceId === "one").busy, 1);
  assert.equal(rows.find((x) => x.instanceId === "two").free, 1);
  assert.equal(
    (await rt.call(principal("admin", "admin", "another"), "admin", "workers"))
      .instances.length,
    0,
  );
  advance();
  const next = await poll();
  assert.ok((await claim("one", next)).unavailable);
  assert.ok((await claim("two", next)).work.epoch > work.epoch);
  for (let i = 0; i < 8; i++) advance();
  assert.ok((await list()).every((x) => !x.online && !x.free));
  await assert.rejects(presence("one", "1"), { code: "CONFLICT" });
});

test("a lost broker delivery retries only the unclaimed head, across Runtime restart", async (t) => {
  const dir = await mkdtemp(join(tmpdir(), "agentrt-mq-"));
  t.after(() => rm(dir, { force: true, recursive: true }));
  const { rt, advance, submit, restart } = await setup(t, [], {
    file: join(dir, "state.db"),
    dispatch: { harness: "probe", target: "desk" },
  });
  const first = await submit("first");
  await submit("queued");
  const relay = principal("relay");
  const [delivery] = (await rt.call(relay, "admin", "poll")).items;
  await rt.call(relay, "admin", "ack", {
    messageId: delivery.hint.messageId,
    receipt: delivery.receipt,
  });
  const recovered = await restart();
  assert.equal((await recovered.call(relay, "admin", "poll")).items.length, 0);
  for (let i = 0; i < 6; i++) advance();
  const { items } = await recovered.call(relay, "admin", "poll");
  assert.equal(items.length, 1);
  assert.equal(items[0].hint.turnId, first);
  assert.equal(items[0].hint.dispatchId, delivery.hint.dispatchId);
  assert.notEqual(items[0].receipt, delivery.receipt);
  const external = await recovered.call(
    principal("worker"),
    "worker",
    "claim",
    { harness: "probe", stateVersion: "1" },
  );
  assert.equal(external.work.turnId, first);
});

test("Runtime diagnostics follow a committed Turn across lease recovery without recording user input", async (t) => {
  const { createServer } = await import("node:http");
  const { httpHost } = await import("../../runtime/server/dist/server.js");
  const { Observability } =
    await import("../../runtime/server/dist/observability.js");
  const { rt, advance, claim, commit } = await setup(t);
  const serve = async (s) => {
    await new Promise((resolve) => s.listen(0, "127.0.0.1", resolve));
    t.after(() => s.close());
    return "http://127.0.0.1:" + s.address().port;
  };
  const spans = [];
  const sink = await serve(
    createServer(async (req, res) => {
      let body = "";
      for await (const chunk of req) body += chunk;
      spans.push(...JSON.parse(body).resourceSpans[0].scopeSpans[0].spans);
      res.end("{}");
    }),
  );
  const stats = new Observability(sink + "/v1/traces");
  const base = await serve(
    httpHost(
      rt,
      {
        tokens: {
          user: actor,
          root: principal("admin"),
          other: principal("admin", "root", "other"),
        },
      },
      "all",
      undefined,
      stats,
    ),
  );
  const traceparent = "00-0123456789abcdef0123456789abcdef-1234567890abcdef-01";
  const get = (path, token = "root", data, accept = "application/json") =>
    fetch(base + path, {
      method: data ? "POST" : "GET",
      headers: {
        Authorization: "Bearer " + token,
        traceparent,
        accept,
        "Content-Type": "application/json",
      },
      body: data && JSON.stringify({ version: "agentrt.v1", data }),
    });
  const shell = await fetch(base + "/ops");
  assert.match(shell.headers.get("content-security-policy"), /nonce-/);
  const html = await shell.text();
  assert.match(html, /Agent Runtime/);
  assert.doesNotThrow(
    () => new Function(html.match(/<script[^>]*>([\s\S]+?)<\/script>/)[1]),
  );
  assert.equal((await fetch(base + "/metrics")).status, 401);
  assert.equal((await get("/metrics", "user")).status, 403);
  const input = {
    sessionId: "s",
    requestId: randomUUID(),
    input: "hidden-user-message",
  };
  const response = await get("/v1/session/submit", "user", input);
  assert.equal(response.status, 200);
  const {
    data: { turnId },
  } = await response.json();
  const first = await claim();
  assert.equal(first.traceparent, traceparent);
  advance();
  const retry = await claim();
  assert.equal(retry.traceparent, traceparent);
  assert.notEqual(first.runId, retry.runId);
  await commit(retry, {
    kind: "complete",
    text: "hidden-answer",
    checkpoint: {},
  });
  const path = "/v1/admin/diagnostics",
    q = { sessionId: "s", turnId };
  assert.equal((await get(path, "user", q)).status, 403);
  assert.equal((await get(path, "other", q)).status, 404);
  const { data } = await (await get(path, "root", q)).json();
  assert.equal(data.traceId, traceparent.split("-")[1]);
  assert.equal(data.status, "succeeded");
  assert.equal(data.events.filter((x) => x.type === "turn.claimed").length, 2);
  const { data: tail } = await (
    await get(path, "root", { ...q, after: Number(data.events.at(-1).seq) })
  ).json();
  assert.deepEqual(tail.events, []);
  const metrics = await (await get("/metrics")).json();
  assert.equal(metrics.counters.turn_claimed_total, 2);
  assert.equal(metrics.counters.turn_queue_seconds_count, 1);
  assert.equal(metrics.counters.turn_duration_seconds_count, 1);
  assert.equal(metrics.gauges.turns_succeeded, 1);
  assert.equal(
    (await (await get("/metrics", "other")).json()).counters.turn_claimed_total,
    undefined,
  );
  assert.match(
    await (await get("/metrics", "root", undefined, "text/plain")).text(),
    /agentrt_turn_claimed_total 2\n/,
  );
  await stats.flush();
  assert.ok(
    spans.some(
      (s) =>
        s.name === "turn.succeeded" &&
        BigInt(s.endTimeUnixNano) > BigInt(s.startTimeUnixNano),
    ),
  );
  assert.ok(
    spans.every(
      (s) =>
        s.traceId === data.traceId &&
        s.parentSpanId === traceparent.split("-")[2],
    ),
  );
  assert.doesNotMatch(
    JSON.stringify([data, metrics, spans]),
    /hidden-|Bearer /,
  );
});
test("Trace sampling and collector outages cannot change a committed receipt", async (t) => {
  const { createServer } = await import("node:http");
  const { Observability } =
    await import("../../runtime/server/dist/observability.js");
  let calls = 0;
  const collector = createServer((req, res) => {
    calls++;
    req.resume();
    res.writeHead(503);
    res.end();
  });
  await new Promise((resolve) => collector.listen(0, "127.0.0.1", resolve));
  t.after(() => collector.close());
  const stats = new Observability(
    "http://127.0.0.1:" + collector.address().port + "/v1/traces",
  );
  const { rt, claim, commit, session } = await setup(t);
  rt.observers.add(stats.mark);
  const parent = "00-0123456789abcdef0123456789abcdef-1234567890abcdef-";
  const data = { sessionId: "s", requestId: "first", input: "private" };
  await rt.call(actor, "session", "submit", data, parent + "00");
  await stats.flush();
  assert.equal(calls, 0);
  await commit(await claim(), {
    kind: "complete",
    text: "finished",
    checkpoint: {},
  });
  const second = { ...data, requestId: "second" };
  const receipt = await rt.call(
    actor,
    "session",
    "submit",
    second,
    parent + "01",
  );
  await stats.flush();
  assert.equal(calls, 1);
  const overview = await rt.call(principal("admin"), "admin", "overview");
  assert.ok(
    stats.snapshot("team", overview, []).counters.trace_dropped_total >= 1,
  );
  assert.deepEqual(await session("submit", second), receipt);
  assert.equal((await claim()).turnId, receipt.turnId);
  await stats.flush();
});
test("embedded Worker waits in memory and wakes on commit without an HTTP listener", async (t) => {
  const { httpHost } = await import("../../runtime/server/dist/server.js");
  const { rt, submit } = await setup(t);
  const host = httpHost(rt, { tokens: { internal: principal("worker") } });
  t.after(() => host.close());
  const rpc = host.workerTransport("internal");
  let claims = 0;
  const call = rt.call.bind(rt);
  rt.call = (p, g, op, d) => {
    if (op === "claim") claims++;
    return call(p, g, op, d);
  };
  const pending = rpc.rpc("worker", "claim", {
    harness: "probe",
    stateVersion: "1",
    waitMs: 4000,
  });
  await new Promise((resolve) => setTimeout(resolve, 450));
  assert.equal(claims, 1);
  assert.equal(host.listening, false);
  const id = await submit("wake");
  assert.equal((await pending).work.turnId, id);
  assert.equal(claims, 2);
});

test("windowed snapshot restores old pending work and pages through 1000 completed turns", async (t) => {
  const { session, submit, claim, commit, rt } = await setup(t, [
    { route: "callback", approval: true, schema: {}, name: "confirm" },
  ]);
  const waiting = await submit("long wait");
  const w = (await commit(await claim(), { kind: "prepare", checkpoint: {} }))
    .work;
  const calls = [
    { name: "confirm", args: { reason: "owner only" }, callId: "c" },
  ];
  await commit(w, {
    kind: "decision",
    decision: { text: "", calls },
    checkpoint: { calls },
  });
  await session("share", {
    subject: "reader",
    role: "viewer",
    requestId: "share",
  });
  await session("openThread", { threadId: "other", requestId: "parallel" });
  let last;
  for (let i = 0; i < 1000; i++) {
    last = await submit("question " + i, "other");
    await commit(await claim(), {
      kind: "complete",
      text: "reply " + i,
      checkpoint: {},
    });
  }
  const view = await session("snapshot", {
    includeMessages: true,
    windowSize: 5,
  });
  assert.equal(view.turns.length, 6);
  assert.equal(view.interactions.length, 1);
  assert.equal(view.interactions[0].turnId, waiting);
  assert.equal(view.interactions[0].args.reason, "owner only");
  const redacted = await rt.call(
    principal("user", "reader"),
    "session",
    "snapshot",
    { sessionId: "s", windowSize: 1 },
  );
  assert.equal(redacted.interactions[0].canRespond, false);
  assert.equal(redacted.interactions[0].args, undefined);
  assert.equal(view.turns[0].turnId, waiting);
  assert.equal(view.turns.at(-1).turnId, last);
  assert.equal(view.messages.length, 10);
  assert.equal(view.messages.at(-1).text, "reply 999");
  const scoped = await session("snapshot", {
    threadId: "other",
    windowSize: 1,
  });
  assert.deepEqual(
    scoped.turns.map((x) => x.turnId),
    [last],
  );
  const full = await session("snapshot", { includeMessages: true });
  assert.equal(full.turns.length, 1001);
  assert.equal(view.cursor, full.cursor);
  const messages = [...view.messages].reverse();
  let cursor = view.historyCursor;
  assert.ok(cursor);
  while (cursor) {
    const page = await session("history", {
      cursor,
      direction: "backward",
      limit: 200,
    });
    messages.push(...page.items);
    cursor = page.cursor;
  }
  assert.deepEqual(messages.reverse(), full.messages);
  t.diagnostic(
    `snapshot bytes: ${JSON.stringify(full).length} full, ${JSON.stringify(view).length} windowed`,
  );
  await assert.rejects(session("snapshot", { windowSize: 0 }));
});
