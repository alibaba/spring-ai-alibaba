import test from "node:test";
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { openDatabase } from "../../runtime/storage/dist/index.js";
import { DurableRuntime } from "../../runtime/core/dist/index.js";
import { identity } from "../../sdk/adapter/typescript/dist/index.js";

async function setup(t, toolName = "read_file") {
  const db = await openDatabase(":memory:");
  let skew = 0;
  const rt = new DurableRuntime(
    {
      transact: (fn) => db.transact((tx) => fn({ ...tx, now: tx.now + skew })),
      close: () => db.close(),
    },
    [],
    30000,
  );
  t.after(() => rt.close());
  const tenant = "test";
  const auth = { tenant, subject: "owner", kind: "user" };
  const definition = {
    id: "example",
    version: "v1",
    harness: "probe",
    stateVersion: "1",
    instructions: "",
    metadata: { personalExecution: true, harnessVersion: "1.2" },
    tools: [
      {
        name: toolName,
        description: "file",
        schema: { type: "object" },
        metadata: { portable: true },
        route: "hands",
        target: "cloud",
        approval: true,
      },
    ],
  };
  rt.deviceAdapters.set("probe", {
    version: "1.2",
    validate: () => {},
    project: (w) => ({
      ...identity(w),
      checkpoint: {},
      modelInput: w.modelInput,
    }),
    accept: (w, d) => ({
      decision: d.decision,
      checkpoint: { ...w.checkpoint, accepted: true },
    }),
  });
  const rpc = (operation, data = {}, sid = "main") =>
    rt.call(
      { ...auth, platform: { operation, sessionId: sid, digest: "signed" } },
      "session",
      operation,
      { sessionId: sid, ...data },
    );
  const claim = (p = {}) =>
    rt
      .call(
        { tenant, subject: "host", kind: "worker", ...p },
        "worker",
        "claim",
        { harness: "probe", stateVersion: "1" },
      )
      .then((x) => x.work);
  const commit = (w, data) =>
    rt
      .call({ tenant, subject: "host", kind: "worker" }, "worker", "commit", {
        ...identity(w),
        commitId: randomUUID(),
        ...data,
      })
      .then((x) => x.work);
  const device = (method, data = {}, deviceId = "laptop", sid = "main") =>
    rpc("device", { deviceId, method, channel: "model", ...data }, sid);
  const beat = (deviceId = "laptop", overrides = {}) =>
    device(
      "heartbeat",
      {
        channel: "heartbeat",
        tools: [toolName, "exec"],
        workspace: "desk",
        manifest: "a".repeat(64),
        stateVersion: "1",
        harness: "probe",
        harnessVersion: "1.2",
        modelEndpoint: "http://127.0.0.1:9999",
        ...overrides,
      },
      deviceId,
    );
  const grant = { allowed: true, until: Date.now() + 864000, generation: 1 };
  for (const sid of ["main", "other"]) {
    await rpc("create", { definition }, sid);
    await rpc("grant", grant, sid);
  }
  await beat();
  const configure = async (revision, harness, tool) => {
    const { devices } = await rpc("placement");
    return {
      expectedPlacementRevision: revision,
      harnessDevice: harness ? "laptop" : null,
      tools: tool ? { [toolName]: "laptop" } : {},
      requestId: randomUUID(),
      confirmDevices: Object.fromEntries(
        devices.map((d) => [d.deviceId, d.confirmation]),
      ),
    };
  };
  const hands = (method, data = {}) =>
    rt.call(
      { tenant, subject: "sandbox", kind: "hands", target: "cloud" },
      "execution",
      method,
      data,
    );
  return {
    rt,
    auth,
    rpc,
    claim,
    commit,
    beat,
    configure,
    device,
    hands,
    expire: () => {
      skew += 31000;
    },
  };
}

test("same session switches among four locations, with approval, device fences and replayed receipts", async (t) => {
  const { rpc, claim, commit, configure, device, beat, hands } = await setup(t);
  await beat("other");
  let rev = 0;
  for (const [onDevice, localTools] of [
    [false, false],
    [false, true],
    [true, true],
    [true, false],
    [false, false],
  ]) {
    const change = await configure(rev, onDevice, localTools);
    const view = await rpc("configurePlacement", change);
    assert.deepEqual(await rpc("configurePlacement", change), view);
    assert.equal(view.revision, ++rev);
    const { turnId } = await rpc("submit", {
      requestId: randomUUID(),
      input: "read",
      expectedPlacementRevision: rev,
    });
    const other = await configure(rev, false, false);
    await assert.rejects(rpc("configurePlacement", other), /unfinished_turns/);
    let w = await claim();
    assert.equal(w.turnId, turnId);
    const infer = async (work, decision) => {
      const model = await commit(work, {
        kind: "prepare",
        checkpoint: { private: "keep" },
        modelInput: { public: true },
      });
      if (!onDevice) {
        assert.equal(
          (await device("claim", { placementRevision: rev })).work,
          undefined,
        );
        return commit(model, {
          kind: "decision",
          decision,
          checkpoint: { accepted: true },
        });
      }
      assert.equal(model, null);
      assert.equal(await claim(), undefined);
      assert.equal(await claim({ workerRole: "model" }), undefined);
      assert.equal(
        (await device("claim", { placementRevision: rev }, "other")).work,
        undefined,
      );
      await assert.rejects(
        device("claim", { placementRevision: rev }, "laptop", "other"),
        /heartbeat required/,
      );
      const { work: job } = await device("claim", { placementRevision: rev });
      assert.deepEqual(job.modelInput, { public: true });
      assert.deepEqual(job.checkpoint, {});
      const data = {
        ...identity(job),
        kind: "response",
        placementRevision: rev,
        decision,
        commitId: randomUUID(),
      };
      await assert.rejects(
        device("commit", { ...data, checkpoint: { forged: true } }),
      );
      const accepted = await device("commit", data);
      assert.deepEqual(await device("commit", data), accepted);
      const decide = await claim();
      assert.equal(decide.phase, "decide");
      return commit(decide, { kind: "decision" });
    };
    await infer(w, {
      text: "",
      calls: [{ name: "read_file", callId: "one", args: { path: "test.md" } }],
    });
    const tool = (method, data = {}) =>
      device(method, { channel: "hands", placementRevision: rev, ...data });
    assert.equal((await hands("claim")).job, undefined);
    assert.equal((await tool("claim")).job, undefined);
    const [approval] = (await rpc("snapshot")).interactions;
    await rpc("control", {
      requestId: randomUUID(),
      action: "approve",
      approved: true,
      turnId,
      interactionId: approval.interactionId,
    });
    assert.equal((await (localTools ? hands : tool)("claim")).job, undefined);
    const receive = localTools ? tool : hands;
    const { job } = await receive("claim");
    assert.equal(job.name, "read_file");
    const proof = {
      sessionId: "main",
      executionId: job.executionId,
      iteration: job.iteration,
    };
    assert.equal(
      (await receive("renew", { ...proof, admit: true })).admission,
      "allowed",
    );
    const observation = {
      ...proof,
      receiptId: randomUUID(),
      status: "succeeded",
      result: { done: true },
    };
    const receipt = await receive("observe", observation);
    assert.deepEqual(await receive("observe", observation), receipt);
    w = await claim();
    assert.equal(w.phase, "apply");
    assert.equal(w.outcomes[0].executionId, job.executionId);
    assert.ok(w.checkpoint.accepted);
    w = await commit(w, {
      kind: "apply",
      resultIds: [receipt.resultId],
      checkpoint: {},
    });
    await infer(w, { text: "finished", calls: [] });
    const turn = await rpc("turn", { turnId });
    assert.equal(turn.status, "succeeded");
    assert.deepEqual(turn.placement, view);
  }
});

test("stale selection, foreign identity, workspace drift, expired lease and concurrent submit are fenced", async (t) => {
  const { rt, auth, rpc, claim, commit, beat, configure, device } =
    await setup(t);
  await assert.rejects(
    rt.call(auth, "session", "device", {
      sessionId: "main",
      channel: "heartbeat",
    }),
    (e) => e.status === 403,
  );
  const plan = await configure(0, true, false);
  await beat("laptop", { manifest: "b".repeat(64) });
  await assert.rejects(
    rpc("configurePlacement", plan),
    /configuration changed/,
  );
  await beat("laptop", { harnessVersion: "2" });
  await assert.rejects(
    rpc("configurePlacement", await configure(0, true, false)),
    /incompatible/,
  );
  await beat();
  await assert.rejects(
    rpc("configurePlacement", { ...plan, tools: { exec: "laptop" } }),
    /tool unavailable/,
  );
  const submit = {
    input: "test",
    requestId: "race",
    expectedPlacementRevision: 0,
  };
  const race = await Promise.allSettled([
    rpc("configurePlacement", plan),
    rpc("submit", submit),
  ]);
  assert.equal(race.filter((r) => r.status === "fulfilled").length, 1);
  assert.equal(race[0].status, "fulfilled");
  await rpc("submit", { ...submit, expectedPlacementRevision: 1 });
  await commit(await claim(), {
    kind: "prepare",
    modelInput: {},
    checkpoint: {},
  });
  const { work } = await device("claim", { placementRevision: 1 });
  assert.equal((await rpc("placement")).deviceStatus.laptop, "online");
  assert.equal((await rpc("placement")).capabilities.protocol, "agentrt.v1");
  await beat("laptop", { workspace: "untrusted" });
  assert.equal((await rpc("placement")).deviceStatus.laptop, "changed");
  await assert.rejects(
    device("renew", { ...identity(work), placementRevision: 1 }),
    /configuration changed/,
  );
  await beat();
  await assert.rejects(
    device("renew", { ...identity(work), placementRevision: 0 }),
    /configuration changed/,
  );
  await assert.rejects(
    device("renew", {
      ...identity(work),
      epoch: work.epoch - 1,
      placementRevision: 1,
    }),
    (e) => e.code === "FENCED",
  );
  await rpc("grant", { allowed: false, generation: 2, until: 0 });
  assert.equal(
    (await device("renew", { ...identity(work), placementRevision: 1 })).stop,
    true,
  );
  assert.equal(
    (await rpc("turn", { turnId: work.turnId })).status,
    "interrupted",
  );
});

test("private model inputs fail closed before crossing the device boundary", async (t) => {
  const { rt, rpc, configure, claim, commit, device } = await setup(t);
  await rpc("configurePlacement", await configure(0, true, false));
  const { turnId } = await rpc("submit", {
    input: "restricted",
    requestId: "guard",
  });
  const prior = rt.deviceAdapters.get("probe");
  const { check } = await import("../../runtime/protocol/dist/index.js");
  rt.deviceAdapters.set("probe", {
    ...prior,
    project: () => check(false, "private message, do not disclose"),
  });
  await commit(await claim(), {
    kind: "prepare",
    modelInput: {},
    checkpoint: {},
  });
  assert.deepEqual(await device("claim", { placementRevision: 1 }), {});
  const turn = await rpc("turn", { turnId });
  assert.equal(turn.status, "failed");
  assert.equal(turn.output, "device_input_restricted");
  assert.equal(await claim(), undefined);
  assert.equal((await rpc("placement")).harnessDevice, "laptop");
});

test("a different session or paired device cannot receive a model step and purging clears only the matching device", async (t) => {
  const { rt, rpc, device, configure, beat, claim, commit } = await setup(t);
  await beat("second");
  await device(
    "heartbeat",
    {
      channel: "heartbeat",
      tools: ["read_file"],
      workspace: "desk",
      manifest: "f".repeat(64),
    },
    "laptop",
    "other",
  );
  await rpc("configurePlacement", await configure(0, true, false));
  await assert.rejects(
    rpc("share", { requestId: "share", subject: "coworker", role: "editor" }),
    (e) => e.status === 409,
  );
  const { turnId } = await rpc("submit", {
    input: "private",
    requestId: "independent",
  });
  await commit(await claim(), {
    kind: "prepare",
    modelInput: {},
    checkpoint: {},
  });
  assert.deepEqual(
    await device("claim", { placementRevision: 1 }, "second"),
    {},
  );
  assert.deepEqual(
    await device("claim", { placementRevision: 1 }, "laptop", "other"),
    {},
  );
  const { work } = await device("claim", { placementRevision: 1 });
  assert.equal(work.turnId, turnId);
  await assert.rejects(
    device("renew", { ...identity(work), placementRevision: 1 }, "second"),
    (e) => e.status === 403,
  );
  await rpc("close", { requestId: "stop" }, "other");
  await rt.call(
    { kind: "admin", subject: "admin", tenant: "test" },
    "admin",
    "purge",
    { sessionId: "other" },
  );
  assert.equal((await rpc("placement")).devices.length, 2);
});

async function pendingFile(t, name = "write_file", approved = true) {
  const setupResult = await setup(t, name);
  const { configure, rpc, claim, commit, device } = setupResult;
  await rpc("configurePlacement", await configure(0, false, true));
  const { turnId } = await rpc("submit", {
    input: "prepare file",
    requestId: "file",
  });
  const work = await claim();
  const model = await commit(work, {
    kind: "prepare",
    checkpoint: {},
    modelInput: {},
  });
  await commit(model, {
    kind: "decision",
    decision: {
      text: "",
      calls: [{ name, callId: "write", args: { path: "a.md" } }],
    },
    checkpoint: {},
  });
  const [approval] = (await rpc("snapshot")).interactions;
  const control = (action, extra = {}) =>
    rpc("control", { turnId, action, requestId: randomUUID(), ...extra });
  await control("approve", { approved, interactionId: approval.interactionId });
  const tool = (method, payload = {}) =>
    device(method, { channel: "hands", placementRevision: 1, ...payload });
  return { ...setupResult, control, turnId, tool };
}

test("a lost claim is fenced before admission and can still start the original operation", async (t) => {
  const { tool, expire, control, turnId, rpc } = await pendingFile(t);
  const { job } = await tool("claim");
  assert.equal(job.action, "start");
  const lease = { executionId: job.executionId, iteration: job.iteration };
  await assert.rejects(
    tool("observe", {
      ...lease,
      receiptId: randomUUID(),
      status: "succeeded",
      result: {},
    }),
    (e) => e.status === 403,
  );
  await control("pause");
  assert.equal(
    (await tool("renew", { ...lease, admit: true })).admission,
    "deferred",
  );
  expire();
  await control("resume");
  const next = (await tool("claim")).job;
  assert.equal(next.action, "start");
  assert.equal(next.executionId, job.executionId);
  assert.ok(next.iteration > job.iteration);
  await assert.rejects(
    tool("renew", { ...lease, admit: true }),
    (e) => e.code === "FENCED",
  );
  await control("cancel");
  assert.equal((await rpc("turn", { turnId })).status, "canceled");
});

test("cancellation after permanent device loss resolves reads but fences uncertain writes until verified", async (t) => {
  for (const name of ["read_file", "write_file"]) {
    const { tool, expire, control, rpc, turnId, rt } = await pendingFile(
      t,
      name,
    );
    const { job } = await tool("claim");
    const lease = { executionId: job.executionId, iteration: job.iteration };
    assert.equal(
      (await tool("renew", { ...lease, admit: true })).admission,
      "allowed",
    );
    await control("cancel");
    if (name === "write_file") {
      assert.equal((await rpc("turn", { turnId })).status, "canceling");
      expire();
      await rt.expireDue();
      assert.equal((await rpc("snapshot")).tools[0].status, "unknown");
      await assert.rejects(
        tool("observe", {
          ...lease,
          receiptId: "late",
          status: "succeeded",
          result: {},
        }),
        (e) => e.code === "FENCED",
      );
      await rt.call(
        { tenant: "test", subject: "admin", kind: "admin" },
        "admin",
        "reconcile",
        {
          sessionId: "main",
          executionId: job.executionId,
          requestId: "case",
          status: "canceled",
          evidence: "Verified no file created",
        },
      );
    }
    assert.equal((await rpc("turn", { turnId })).status, "canceled");
  }
});

test("approval denial is distinguishable from a tool error without exposing a private result", async (t) => {
  const { rpc, tool } = await pendingFile(t, "write_file", false);
  const [call] = (await rpc("snapshot")).tools;
  assert.equal(call.denied, true);
  assert.equal(call.status, "failed");
  assert.ok(!call.outcome && !call.args);
  assert.equal((await tool("claim")).job, undefined);
});
