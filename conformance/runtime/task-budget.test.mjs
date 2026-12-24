import { test } from "node:test";
import assert from "node:assert/strict";
import { openDatabase } from "../../runtime/storage/dist/index.js";
import { DurableRuntime } from "../../runtime/core/dist/index.js";

const binding = { rootSessionId: "router", rootTurnId: "a".repeat(64) };
const def = {
  id: "team",
  version: "1",
  stateVersion: "1",
  harness: "fixture",
  instructions: "Use approved tools",
  tools: [
    {
      name: "branch",
      schema: { type: "object" },
      route: "callback",
      metadata: { childTask: true },
    },
  ],
};
async function setup(t) {
  const db = await openDatabase(":memory:");
  let skew = 0;
  const rt = new DurableRuntime(
    {
      transact: (run, ro) =>
        db.transact((tx) => run({ ...tx, now: tx.now + skew }), ro),
      close: () => db.close(),
    },
    [],
    2000,
  );
  t.after(() => rt.close());
  const worker = { tenant: "t", subject: "instance", kind: "worker" };
  const rpc = (
    sessionId,
    operation,
    data = {},
    tenant = "t",
    subject = "owner",
  ) =>
    rt.call(
      {
        tenant,
        subject,
        kind: "user",
        platform: { sessionId, operation, digest: "trusted" },
      },
      "session",
      operation,
      { sessionId, ...data },
    );
  const create = async (sid, tenant, subject) => {
    await rpc(sid, "create", { definition: def }, tenant, subject);
    await rpc(
      sid,
      "grant",
      { generation: 1, allowed: true, until: Date.now() + 60000 },
      tenant,
      subject,
    );
  };
  const claim = async () =>
    (
      await rt.call(worker, "worker", "claim", {
        harness: "fixture",
        stateVersion: "1",
      })
    ).work;
  const commit = (work, kind, extra = {}) =>
    rt.call(worker, "worker", "commit", {
      ...work,
      kind,
      commitId: kind,
      checkpoint: {},
      ...extra,
    });
  const submit = (sid, turnId, extra = {}, tenant, subject) =>
    rpc(
      sid,
      "submit",
      {
        requestId: "request-" + turnId,
        turnId,
        input: "work",
        taskBudget: { ...binding, ...extra },
      },
      tenant,
      subject,
    );
  const root = async (limit, parallelism) => {
    await create("router");
    return submit("router", binding.rootTurnId, {
      maxModelCalls: limit,
      maxParallel: parallelism,
      deadline: Date.now() + 50000,
    });
  };
  return {
    root,
    used: async () =>
      (
        await db.transact(
          (tx) =>
            tx.one(
              "SELECT used FROM agentrt_task_budgets WHERE tenant=? AND sid=? AND turn_id=?",
              "t",
              binding.rootSessionId,
              binding.rootTurnId,
            ),
          true,
        )
      ).used,
    create,
    rpc,
    submit,
    claim,
    commit,
    advance: () => (skew += 5000),
  };
}
test("signed task budgets charge one attempt across instances and aggregate only admitted children", async (t) => {
  const { root, create, rpc, submit, claim, commit, advance } = await setup(t);
  await root(2, 1);
  const first = await claim();
  const prepared = await commit(first, "prepare");
  assert.deepEqual(
    await commit(first, "prepare"),
    JSON.parse(JSON.stringify(prepared)),
  );
  await commit(prepared.work, "decision", {
    decision: { text: "done", calls: [] },
  });
  await create("branch");
  const request = await submit("branch", "b".repeat(64));
  assert.deepEqual(await submit("branch", "b".repeat(64)), request);
  const branch = await claim();
  await commit(branch, "prepare");
  await create("another");
  await assert.rejects(
    submit("another", "c".repeat(64)),
    (e) => e.status === 409,
  );
  const queried = { turnId: binding.rootTurnId, includeChildren: true };
  assert.equal((await rpc("router", "usage", queried)).modelAttempts, 2);
  assert.equal(
    (await rpc("router", "usage", { turnId: binding.rootTurnId }))
      .modelAttempts,
    1,
  );
  advance();
  assert.equal(await claim(), undefined);
  assert.equal((await rpc("branch", "turn", request)).status, "failed");
  assert.equal((await rpc("router", "usage", queried)).modelAttempts, 2);
  await create("wrong-tenant", "elsewhere");
  await assert.rejects(
    submit("wrong-tenant", "d".repeat(64), {}, "elsewhere"),
    (e) => e.status === 403,
  );
  await create("wrong-owner", "t", "other");
  await assert.rejects(
    submit("wrong-owner", "d".repeat(64), {}, "t", "other"),
    (e) => e.status === 403,
  );
});
test("an oversized delegation is rejected before the first callback", async (t) => {
  const { root, rpc, claim, commit } = await setup(t);
  const receipt = await root(4, 1);
  const work = await claim();
  const prepared = await commit(work, "prepare");
  await commit(prepared.work, "decision", {
    decision: {
      text: "",
      calls: ["one", "two"].map((callId) => ({
        callId,
        name: "branch",
        args: {},
      })),
    },
  });
  assert.equal((await rpc("router", "turn", receipt)).status, "failed");
  assert.deepEqual((await rpc("router", "pending")).callbacks, []);
});

test("a session principal cannot forge platform budget membership", async (t) => {
  const rt = new DurableRuntime(await openDatabase(":memory:"), [def]);
  t.after(() => rt.close());
  const rpc = (operation, data) =>
    rt.call(
      { kind: "user", subject: "owner", tenant: "t" },
      "session",
      operation,
      { sessionId: "u", ...data },
    );
  await rpc("create", { agentId: def.id });
  await assert.rejects(
    rpc("submit", { requestId: "forged", input: "work", taskBudget: binding }),
    (e) => e.status === 403,
  );
  assert.equal((await rpc("snapshot", {})).turns.length, 0);
});

test("only one competing child can consume the remaining task budget", async (t) => {
  const { root, create, rpc, submit, claim, commit } = await setup(t);
  await root(2, 2);
  const first = await commit(await claim(), "prepare");
  await commit(first.work, "decision", {
    decision: { text: "done", calls: [] },
  });
  await create("left");
  await create("right");
  await Promise.all([
    submit("left", "c".repeat(64)),
    submit("right", "d".repeat(64)),
  ]);
  const [left, right] = await Promise.all([claim(), claim()]);
  const results = await Promise.all([
    commit(left, "prepare"),
    commit(right, "prepare"),
  ]);
  assert.deepEqual(results.map((r) => r.status).sort(), ["failed", "running"]);
  const totals = await rpc("router", "usage", {
    turnId: binding.rootTurnId,
    includeChildren: true,
  });
  assert.equal(totals.modelAttempts, 2);
  assert.equal(totals.turns, 3);
});

test("root and branch lease recovery use the same budget as metering", async (t) => {
  const { root, create, rpc, submit, claim, commit, advance, used } =
    await setup(t);
  await root(4, 2);
  const totals = () =>
    rpc("router", "usage", {
      turnId: binding.rootTurnId,
      includeChildren: true,
    });
  async function loseWorker(turnId, before) {
    const original = await claim();
    assert.equal(original.turnId, turnId);
    const prepared = await commit(original, "prepare");
    assert.equal(await used(), before + 1);
    assert.equal((await totals()).modelAttempts, before + 1);
    advance();
    const resumed = await claim();
    assert.equal(resumed.turnId, turnId);
    assert.notEqual(resumed.epoch, original.epoch);
    assert.equal(resumed.attempt, 2);
    const response = {
      decision: { text: "recovered", calls: [] },
      usage: { input: 8, output: 3 },
    };
    await assert.rejects(
      commit(prepared.work, "decision", { ...response, commitId: "stale" }),
      (e) => e.code === "FENCED",
    );
    await commit(resumed, "decision", response);
    await commit(resumed, "decision", response);
    assert.equal(await used(), before + 2);
    assert.equal((await totals()).modelAttempts, before + 2);
  }
  await loseWorker(binding.rootTurnId, 0);
  await create("branch");
  const receipt = await submit("branch", "b".repeat(64));
  await loseWorker(receipt.turnId, 2);
  const usage = await totals();
  assert.equal(usage.logicalModelCalls, 2);
  assert.equal(usage.modelAttempts, 4);
  assert.equal(usage.unmeteredAttempts, 2);
  assert.equal(usage.inputTokens, 16);
  assert.equal(usage.outputTokens, 6);
});
