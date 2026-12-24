import { test } from "node:test";
import assert from "node:assert/strict";
import { createHash, createHmac, randomUUID } from "node:crypto";
import { openDatabase } from "../../runtime/storage/dist/index.js";
import { DurableRuntime } from "../../runtime/core/dist/index.js";
import { httpHost } from "../../runtime/server/dist/server.js";

const def = {
  id: "task",
  version: "7",
  harness: "probe",
  stateVersion: "1",
  instructions: "frozen",
  tools: [],
};
const tenant = "org",
  subject = "caller";
const user = { kind: "user", subject, tenant };
const worker = { tenant, kind: "worker", subject: "worker" };
const platform = (operation, sessionId = "s") => ({
  ...user,
  platform: { sessionId, operation, digest: "internal" },
});
test("platform delegation binds exact method, path, session, body and lifetime", async (t) => {
  const rt = new DurableRuntime(await openDatabase(":memory:"));
  const platformKey = randomUUID();
  const host = httpHost(rt, { platformKey, tokens: { ordinary: user } });
  await new Promise((resolve) => host.listen(0, "127.0.0.1", resolve));
  t.after(async () => {
    host.close();
    await rt.close();
  });
  const body = JSON.stringify({
    version: "agentrt.v1",
    data: { sessionId: "s", definition: def },
  });
  const token = (changes = {}) => {
    const payload = Buffer.from(
      JSON.stringify({
        operation: "create",
        sessionId: "s",
        tenant,
        subject,
        exp: Date.now() + 30000,
        digest: createHash("sha256").update(body).digest("hex"),
        ...changes,
      }),
    ).toString("base64url");
    const input = "platform.v1." + payload;
    return (
      input +
      "." +
      createHmac("sha256", platformKey).update(input).digest("base64url")
    );
  };
  const call = async (key, op = "create", data = body) =>
    (
      await fetch(
        "http://127.0.0.1:" + host.address().port + "/v1/session/" + op,
        {
          method: "POST",
          headers: { Authorization: "Bearer " + key },
          body: data,
        },
      )
    ).status;
  assert.equal(await call(token({ exp: 0 })), 403);
  assert.equal(await call(token({ sessionId: "wrong" })), 403);
  assert.equal(await call(token(), "grant"), 403);
  assert.equal(await call(token(), "create", body + " "), 403);
  assert.equal(await call("ordinary"), 403);
  assert.equal(await call(token()), 200);
  assert.equal(await call(token()), 200);
  assert.deepEqual((await rt.call(user, "session", "list", {})).items, []);
  assert.equal(
    await call(
      "ordinary",
      "snapshot",
      JSON.stringify({ version: "agentrt.v1", data: { sessionId: "s" } }),
    ),
    403,
  );
});
test("grant expiry parks without exhausting model attempts, renewal wakes the original turn and old leases stay fenced", async (t) => {
  const db = await openDatabase(":memory:");
  let skew = 0;
  const rt = new DurableRuntime({
    transact: (fn, ro) =>
      db.transact((tx) => fn({ ...tx, now: tx.now + skew }), ro),
    close: () => db.close(),
  });
  t.after(() => rt.close());
  const rpc = (op, args = {}) =>
    rt.call(platform(op), "session", op, { sessionId: "s", ...args });
  const claim = async () =>
    (
      await rt.call(worker, "worker", "claim", {
        harness: "probe",
        stateVersion: "1",
      })
    ).work;
  const request = { requestId: "r", input: "first" };
  await rpc("create", { definition: def });
  await assert.rejects(rpc("submit", request), (e) => e.status === 403);
  const until = Date.now() + 2000;
  await rpc("grant", { generation: 1, allowed: true, until });
  const receipt = await rpc("submit", request);
  assert.deepEqual((await rpc("receipt", { requestId: "r" })).result, receipt);
  const first = await claim();
  skew = 3000;
  assert.equal((await rt.call(worker, "worker", "renew", first)).stop, true);
  assert.equal((await rpc("turn", receipt)).reason, "execution_grant");
  assert.deepEqual(await rpc("submit", request), receipt);
  assert.equal(await claim(), undefined);
  const live = { generation: 2, allowed: true, until: until + 5000 };
  await rpc("grant", live);
  await rpc("grant", { generation: 1, allowed: false, until: 0 });
  const second = await claim();
  assert.equal(second.turnId, first.turnId);
  assert.ok(second.epoch > first.epoch);
  assert.equal(second.attempt, first.attempt);
  await assert.rejects(
    rt.call(worker, "worker", "renew", first),
    (e) => e.code === "FENCED",
  );
  await rpc("grant", { generation: 3, allowed: false, until: 0 });
  assert.equal((await rt.call(worker, "worker", "renew", second)).stop, true);
  await rpc("grant", live);
  await assert.rejects(
    rpc("submit", { requestId: "next", input: "next" }),
    (e) => e.status === 403,
  );
  assert.equal((await rpc("snapshot")).turns.length, 1);
});

test("model attempt limit survives a lost worker and the pending view excludes terminal turns", async (t) => {
  const db = await openDatabase(":memory:");
  let skew = 0;
  const rt = new DurableRuntime(
    {
      transact: (fn, ro) =>
        db.transact((tx) => fn({ ...tx, now: tx.now + skew }), ro),
      close: () => db.close(),
    },
    [],
    2000,
  );
  t.after(() => rt.close());
  const rpc = (op, args = {}) =>
    rt.call(platform(op), "session", op, { sessionId: "s", ...args });
  const claim = async () =>
    (
      await rt.call(worker, "worker", "claim", {
        harness: "probe",
        stateVersion: "1",
      })
    ).work;
  await rpc("create", { definition: def });
  await rpc("grant", {
    generation: 1,
    allowed: true,
    until: Date.now() + 60000,
  });
  const receipt = await rpc("submit", {
    requestId: "bounded",
    input: "hello",
    maxModelCalls: 1,
  });
  assert.deepEqual(await rpc("pending"), {
    active: true,
    activeTurns: [receipt.turnId],
    callbacks: [],
  });
  await rt.call(worker, "worker", "commit", {
    ...(await claim()),
    commitId: "prepare",
    kind: "prepare",
    checkpoint: {},
  });
  skew = 5000;
  assert.equal(await claim(), undefined);
  const turn = await rpc("turn", receipt);
  assert.equal(turn.status, "failed");
  assert.equal(turn.modelCalls, 1);
  assert.deepEqual(await rpc("pending"), {
    active: false,
    activeTurns: [],
    callbacks: [],
  });
});

test("server-scoped model queues isolate claims, renewals, commits and unbound work", async (t) => {
  const rt = new DurableRuntime(await openDatabase(":memory:"));
  t.after(() => rt.close());
  const rpc = (sid, op, args) =>
    rt.call(platform(op, sid), "session", op, { sessionId: sid, ...args });
  const claim = async (p) =>
    (
      await rt.call(p, "worker", "claim", {
        harness: "probe",
        stateVersion: "1",
        modelRoutes: ["left"],
      })
    ).work;
  for (const sid of ["left", "right", "unbound"]) {
    await rpc(sid, "create", {
      definition: {
        ...def,
        model: "same-model",
        modelOptions: { temperature: 0, topP: 0.3 },
        ...(sid === "unbound" ? {} : { modelRoute: sid }),
      },
    });
    await rpc(sid, "grant", {
      generation: 1,
      allowed: true,
      until: Date.now() + 60000,
    });
    await rpc(sid, "submit", { input: "start", requestId: "start" });
  }
  assert.equal((await claim(worker)).sessionId, "unbound");
  assert.equal(await claim(worker), undefined);
  const right = { ...worker, modelRoutes: ["right"] };
  const left = { ...worker, modelRoutes: ["left"] };
  const second = await claim(right);
  assert.equal(second.sessionId, "right");
  assert.equal(second.definition.modelOptions.topP, 0.3);
  for (const op of ["renew", "commit", "context"])
    await assert.rejects(
      rt.call(left, "worker", op, second),
      (e) => e.status === 403,
    );
  assert.equal((await claim(left)).sessionId, "left");
  await assert.rejects(
    rpc("bad", "create", {
      definition: { ...def, modelOptions: { headers: {} } },
    }),
    (e) => e.status === 400,
  );
});
test("an approved Hands call must match the frozen target and arguments at provider start", async (t) => {
  const rt = new DurableRuntime(await openDatabase(":memory:"));
  t.after(() => rt.close());
  const rpc = (op, args = {}) =>
    rt.call(platform(op), "session", op, { sessionId: "s", ...args });
  const hands = { tenant, kind: "hands", target: "desk", subject: "local" };
  const claim = async () =>
    (await rt.call(hands, "execution", "claim", {})).job;
  const grant = { allowed: true, until: Date.now() + 60000, generation: 1 };
  await rpc("create", {
    definition: {
      ...def,
      tools: [
        {
          name: "inspect",
          description: "check",
          route: "hands",
          target: "desk",
          schema: { type: "object" },
          approval: true,
        },
      ],
    },
  });
  await rpc("grant", grant);
  const { turnId } = await rpc("submit", { input: "run", requestId: "r" });
  const first = (
    await rt.call(worker, "worker", "claim", {
      harness: "probe",
      stateVersion: "1",
    })
  ).work;
  const step = async (w, cmd) =>
    rt.call(worker, "worker", "commit", {
      ...w,
      commitId: randomUUID(),
      checkpoint: {},
      ...cmd,
    });
  const { work } = await step(first, { kind: "prepare" });
  await step(work, {
    kind: "decision",
    decision: {
      text: "",
      calls: [{ name: "inspect", callId: "one", args: { item: 17 } }],
    },
  });
  assert.equal(await claim(), undefined);
  const [ask] = (await rpc("snapshot")).interactions;
  await rpc("control", {
    turnId,
    interactionId: ask.interactionId,
    requestId: "approve",
    action: "approve",
    approved: true,
  });
  const job = await claim();
  assert.equal((await rpc("authorizeTool", job)).status, "allowed");
  for (const changed of [
    { target: "different" },
    { args: { item: 2 } },
    { turnId: "other" },
    { callId: "two" },
  ])
    await assert.rejects(
      rpc("authorizeTool", { ...job, ...changed }),
      (e) => e.status === 403,
    );
  await rpc("grant", { ...grant, generation: 2, until: 0 });
  assert.equal((await rpc("authorizeTool", job)).status, "deferred");
  await rpc("grant", { ...grant, generation: 3, allowed: false });
  assert.equal((await rpc("authorizeTool", job)).status, "denied");
});

test("only a signed platform request can reserve a Turn ID and replay the same admission", async (t) => {
  const rt = new DurableRuntime(await openDatabase(":memory:"));
  t.after(() => rt.close());
  const rpc = (op, data = {}) =>
    rt.call(platform(op), "session", op, { sessionId: "s", ...data });
  await rpc("create", { definition: def });
  await rpc("grant", {
    generation: 1,
    allowed: true,
    until: Date.now() + 60000,
  });
  const fixed = "b".repeat(64);
  const data = { requestId: "cmd", turnId: fixed, input: "work" };
  const first = await rpc("submit", data);
  assert.equal(first.turnId, fixed);
  assert.deepEqual(await rpc("submit", data), first);
  assert.deepEqual((await rpc("pending")).activeTurns, [fixed]);
  assert.equal((await rpc("snapshot")).turns.length, 1);
  await assert.rejects(
    rpc("submit", { ...data, input: "changed" }),
    (e) => e.status === 409,
  );
  await rt.call({ ...user, kind: "admin" }, "session", "create", {
    sessionId: "standalone",
    definition: def,
  });
  await assert.rejects(
    rt.call(user, "session", "submit", { sessionId: "standalone", ...data }),
    (e) => e.status === 403,
  );
});

test("platform fork requires an idle source at the requested sequence and cannot reuse another session", async (t) => {
  const rt = new DurableRuntime(await openDatabase(":memory:"));
  t.after(() => rt.close());
  const call = (sessionId, op, data = {}) =>
    rt.call(platform(op, sessionId), "session", op, { sessionId, ...data });
  await call("src", "create", { definition: def });
  await call("src", "grant", {
    generation: 1,
    allowed: true,
    until: Date.now() + 60000,
  });
  const position = Number((await call("src", "snapshot")).sequence);
  const body = { definition: def, fork: { source: "src", position } };
  await assert.rejects(
    call("copy", "create", { ...body, fork: { source: "src", position: 0 } }),
    (e) => e.status === 409,
  );
  const result = await call("copy", "create", body);
  assert.deepEqual(await call("copy", "create", body), result);
  assert.equal(result.sessionId, "copy");
  await call("src", "submit", { input: "busy", requestId: "req" });
  const seq = Number((await call("src", "snapshot")).sequence);
  await assert.rejects(
    call("busy", "create", { ...body, fork: { source: "src", position: seq } }),
    (e) => e.status === 409,
  );
});

test("platform session fork seeds the chosen visible business state without later edits", async (t) => {
  const rt = new DurableRuntime(await openDatabase(":memory:"));
  t.after(() => rt.close());
  const call = (sessionId, op, data = {}) =>
    rt.call(platform(op, sessionId), "session", op, { sessionId, ...data });
  await call("src", "create", { definition: def });
  await call("src", "grant", {
    generation: 1,
    allowed: true,
    until: Date.now() + 60000,
  });
  const positions = [];
  for (let i = 0; i < 2; i++) {
    await call("src", "submit", { input: "progress", requestId: "req" + i });
    const { work } = await rt.call(worker, "worker", "claim", {
      harness: "probe",
      stateVersion: "1",
    });
    await rt.call(worker, "worker", "commit", {
      ...work,
      commitId: randomUUID(),
      kind: "complete",
      checkpoint: { secret: "hidden" },
      text: "ok",
      stateChange: {
        baseVersion: i,
        patch: [{ op: "add", path: "/count", value: i }],
      },
    });
    positions.push((await call("src", "checkpoints")).headPosition);
  }
  await call("copy", "create", {
    definition: def,
    fork: { source: "src", position: positions[0] },
  });
  const snapshot = await call("copy", "snapshot");
  assert.deepEqual(snapshot.threads[0].observable, {
    version: 1,
    value: { count: 0 },
  });
  assert.equal(JSON.stringify(snapshot).includes("hidden"), false);
  assert.equal(snapshot.turns.length, 0);
});

test("revoked callbacks can verify only the already canceled matching child", async (t) => {
  const rt = new DurableRuntime(await openDatabase(":memory:"));
  t.after(() => rt.close());
  const rpc = (sid, op, data = {}) =>
    rt.call(platform(op, sid), "session", op, { sessionId: sid, ...data });
  const open = async (sid) => {
    await rpc(sid, "create", {
      definition: {
        ...def,
        tools: [
          { name: "branch", route: "callback", schema: { type: "object" } },
        ],
      },
    });
    await rpc(sid, "grant", {
      generation: 1,
      allowed: true,
      until: Date.now() + 60000,
    });
  };
  await open("parent");
  await open("child");
  await open("other");
  const parent = await rpc("parent", "submit", {
    requestId: "root",
    input: "work",
  });
  const { work } = await rt.call(worker, "worker", "claim", {
    harness: def.harness,
    stateVersion: def.stateVersion,
  });
  await rt.call(worker, "worker", "commit", {
    ...work,
    commitId: "call",
    kind: "dispatch",
    checkpoint: {},
    calls: [{ name: "branch", callId: "call", args: { input: "restricted" } }],
  });
  const [call] = (await rpc("parent", "pending")).callbacks;
  const child = await rpc("child", "submit", {
    requestId: call.executionId,
    input: "work",
  });
  const other = await rpc("other", "submit", {
    requestId: "different",
    input: "unrelated",
  });
  await rpc("other", "control", {
    turnId: other.turnId,
    requestId: "stop-other",
    action: "cancel",
  });
  const verify = {
    action: "confirmChildCancellation",
    turnId: parent.turnId,
    executionId: call.executionId,
    childSessionId: "child",
    requestId: "verify",
  };
  await assert.rejects(
    rpc("parent", "control", verify),
    (e) => e.status === 409,
  );
  await rpc("parent", "control", {
    turnId: parent.turnId,
    requestId: "stop",
    action: "cancel",
  });
  await rpc("parent", "grant", { generation: 2, allowed: false, until: 0 });
  const pending = await rpc("parent", "pending");
  assert.deepEqual(pending.callbacks, []);
  assert.deepEqual(pending.cancellationChecks, [
    { executionId: call.executionId, turnId: parent.turnId },
  ]);
  assert.ok(!JSON.stringify(pending).includes("restricted"));
  await assert.rejects(
    rpc("parent", "control", {
      ...verify,
      action: "respond",
      interactionId: call.interactionId,
      result: "override",
    }),
    (e) => e.status === 403,
  );
  await assert.rejects(
    rpc("parent", "control", { ...verify, childSessionId: "other" }),
    (e) => e.status === 409,
  );
  await assert.rejects(
    rpc("parent", "control", verify),
    (e) => e.status === 409,
  );
  assert.equal((await rpc("child", "turn", child)).status, "queued");
  await rpc("child", "control", {
    turnId: child.turnId,
    requestId: "stop-branch",
    action: "cancel",
  });
  await assert.rejects(
    rpc("parent", "control", { ...verify, result: "override" }),
    (e) => e.status === 409,
  );
  const accepted = await rpc("parent", "control", verify);
  assert.deepEqual(await rpc("parent", "control", verify), accepted);
  assert.equal((await rpc("parent", "turn", parent)).status, "canceled");
  assert.deepEqual(await rpc("parent", "pending"), {
    active: false,
    activeTurns: [],
    callbacks: [],
  });
  assert.equal((await rpc("parent", "usage")).modelAttempts, 0);
  assert.equal((await rpc("child", "usage")).turns, 1);
});
