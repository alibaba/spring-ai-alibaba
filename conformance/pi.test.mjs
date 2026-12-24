import { test } from "node:test";
import assert from "node:assert/strict";
import { randomUUID } from "node:crypto";
import { mkdtemp, mkdir, writeFile, rm, realpath } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { piAdapter } from "../harnesses/pi/dist/index.js";
import {
  projectDeviceWork,
  acceptDeviceDecision,
  validateDeviceCheckpoint,
} from "../harnesses/pi/dist/portable.js";
import { adapter } from "../harnesses/typescript/dist/adapter.js";
import { binding } from "../harnesses/workspace/dist/index.js";
import { fixture } from "../tests/runtime/e2e/fixture.mjs";
import { DurableRuntime } from "../runtime/core/dist/index.js";
import { openDatabase } from "../runtime/storage/dist/index.js";
import { identity } from "../sdk/adapter/typescript/dist/index.js";

const copy = (value) => JSON.parse(JSON.stringify(value));
const base = {
  sessionId: "s",
  threadId: "main",
  turnId: "t1",
  runId: "r",
  revision: 1,
  epoch: 1,
  attempt: 1,
  phase: "ready",
  input: "Inspect the project.",
  subject: "internal-user",
  business: { hidden: "private-business" },
  checkpoint: {},
  outcomes: [],
  controls: [],
  appState: { hidden: "private-app-state" },
  locals: [],
  definition: {
    id: "default",
    version: "version-1",
    stateVersion: "1",
    harness: "pi",
    instructions: "Help with projects.",
    model: "fixture",
    tools: [],
    skills: { review: "version-1" },
    metadata: {
      resources: { workspaceVersion: 3, skills: { review: "version-1" } },
    },
  },
};
const fileTool = {
  name: "read_file",
  description: "Read one file",
  route: "hands",
  target: "private-target",
  schema: { type: "object", properties: { project: { type: "string" } } },
  metadata: { portable: true, binding: "private-binding" },
};
const modelWork = (work, prepared) => ({
  ...work,
  phase: "model",
  modelInput: prepared.modelInput,
  checkpoint: prepared.checkpoint,
});
async function setup(t) {
  const model = await fixture();
  model.options.calls = [];
  const headers = [];
  model.server.on("request", (req) => headers.push(req.headers.authorization));
  t.after(() => {
    model.server.close();
    model.server.closeAllConnections();
  });
  const config = {
    model: "fixture",
    apiKey: "trusted-credential",
    baseURL: model.url + "/v1",
    stream: true,
  };
  const host = (overrides = {}) => {
    const local = { ...config, ...overrides };
    const worker = piAdapter(local, adapter(local));
    return async (
      work,
      preview = async () => {},
      signal = new AbortController().signal,
    ) => copy(await worker(copy(work), signal, preview));
  };
  return { host, model, headers };
}

test("Pi device receives the exact model input, not worker state. Parallel receipts resume by ID", async (t) => {
  const { host, model, headers } = await setup(t);
  const trusted = host(),
    device = host({ apiKey: "device-credential" });
  const work = copy(base);
  work.definition.tools = [fileTool];
  const request = modelWork(work, await trusted(work));
  request.operation = { stepId: "step", operationId: "op", attemptId: "a" };
  request.controls = [{ input: "private-control" }];
  request.modelInput.headers = { authorization: "private-key" };
  model.options.calls = ["read_file", "read_file"];
  const projected = projectDeviceWork(request);
  assert.doesNotMatch(
    JSON.stringify(projected),
    /internal-user|private-|trusted-credential|device-credential|agentrt-pi-|node_modules/,
  );
  assert.deepEqual(projected.checkpoint, {});
  assert.deepEqual(projected.operation, request.operation);
  const deviceReply = await device(projected);
  assert.equal(deviceReply.checkpoint, undefined);
  assert.equal(deviceReply.rawResponse, undefined);
  const cloudReply = await trusted(request);
  assert.deepEqual(model.prompts[0], model.prompts[1]);
  assert.deepEqual(headers, [
    "Bearer device-credential",
    "Bearer trusted-credential",
  ]);
  assert.deepEqual(cloudReply.usage, deviceReply.usage);
  const { decision, usage } = deviceReply;
  assert.equal(decision.calls.length, 2);
  const answers = decision.calls.map((c, i) => ({
    ...c,
    executionId: "e" + i,
    resultId: "r" + i,
    result: "file-" + i,
    failed: i === 0,
  }));
  const accepted = acceptDeviceDecision(request, { decision, usage });
  assert.equal(
    request.checkpoint.messages.length + 1,
    accepted.checkpoint.messages.length,
  );
  assert.deepEqual(
    accepted.checkpoint.messages.at(-1).pi.content.map((c) => c.id),
    decision.calls.map((c) => c.callId),
  );
  const applying = {
    ...work,
    phase: "apply",
    checkpoint: accepted.checkpoint,
    outcomes: answers.toReversed(),
  };
  assert.throws(
    () => validateDeviceCheckpoint(accepted.checkpoint, work.definition),
    /Incomplete/,
  );
  await assert.rejects(
    trusted({ ...applying, outcomes: [answers[0], answers[0]] }),
  );
  await assert.rejects(
    trusted({
      ...applying,
      outcomes: [answers[0], { ...answers[1], name: "swapped" }],
    }),
  );
  const applied = await host()(applying);
  assert.deepEqual(applied.resultIds, ["r0", "r1"]);
  const resumed = { ...work, checkpoint: applied.checkpoint };
  const after = modelWork(resumed, await host()(resumed));
  const next = projectDeviceWork(after);
  const receiptMessages = next.modelInput.messages.filter(
    (m) => m.role === "toolResult",
  );
  assert.deepEqual(
    receiptMessages.map((m) => m.toolCallId),
    decision.calls.map((c) => c.callId),
  );
  assert.deepEqual(
    receiptMessages.map((m) => m.isError),
    [true, false],
  );
  const finish = await device(next);
  assert.match(finish.decision.text, /file-1/);
  assert.equal(finish.decision.calls.length, 0);
  const done = acceptDeviceDecision(after, {
    decision: finish.decision,
    usage: finish.usage,
  });
  validateDeviceCheckpoint(done.checkpoint, work.definition);
  const following = {
    ...work,
    turnId: "t2",
    checkpoint: done.checkpoint,
    input: "next",
  };
  const ready = await trusted(following);
  assert.equal(
    ready.modelInput.messages.filter((m) => m.role === "toolResult").length,
    2,
  );
  assert.equal(ready.modelInput.messages.at(-1).content, "next");
});

test("Pi validates version, resources, extension policy and the untrusted device reply", async (t) => {
  const { host, model } = await setup(t);
  const trusted = host();
  const work = copy(base);
  work.definition.tools = [fileTool];
  validateDeviceCheckpoint({}, work.definition);
  const req = modelWork(work, await trusted(work));
  const { checkpoint, definition } = req;
  for (const change of [
    { harness: "codex" },
    { stateVersion: "2" },
    { version: "version-2" },
    { id: "other" },
    { skills: { review: "version-2" } },
    { instructions: "changed" },
    { metadata: { resources: { workspaceVersion: 4 } } },
    { metadata: { pi: { extensions: ["run.js"] } } },
  ]) {
    const modified = { ...definition, ...change };
    assert.throws(() => validateDeviceCheckpoint(checkpoint, modified));
    await assert.rejects(trusted({ ...req, definition: modified }));
  }
  for (const fields of [
    { piBinding: { ...checkpoint.piBinding, sdk: "future" } },
    { piFiles: { "AGENTS.md": "private" } },
    { retrieval: [{}] },
    { signal: {} },
    { extensionState: {} },
    { piRestricted: true },
  ])
    assert.throws(() =>
      projectDeviceWork({ ...req, checkpoint: { ...checkpoint, ...fields } }),
    );
  for (const fields of [
    { documents: [{ body: "secret" }] },
    { business: { privateMemory: { note: "private" } } },
    { input: "Authorization: Bearer do-not-export" },
  ]) {
    const privateWork = { ...work, ...fields };
    assert.throws(() => projectDeviceWork(privateWork)); // ready is always trusted
    const started = modelWork(privateWork, await trusted(privateWork));
    assert.throws(() => projectDeviceWork(started));
  }
  const legacy = copy(checkpoint);
  delete legacy.piBinding;
  assert.throws(() => validateDeviceCheckpoint(legacy, definition));
  assert.equal(
    (await trusted({ ...work, checkpoint: legacy })).checkpoint.piBinding.sdk,
    "1.10.0",
  );
  const call = { name: fileTool.name, callId: "c", args: {} };
  const decision = { text: "", calls: [call] };
  for (const bad of [
    { decision, checkpoint: { messages: [{ role: "tool" }] } },
    { decision, rawResponse: {} },
    { decision: { ...decision, messages: [] } },
    { decision: { ...decision, calls: [{ ...call, result: "forged" }] } },
    { decision: { ...decision, calls: [{ ...call, name: "undeclared" }] } },
    { decision: { ...decision, calls: [call, call] } },
    {
      decision,
      usage: { prompt_tokens: -1, completion_tokens: 2, total_tokens: 1 },
    },
    {
      decision,
      usage: { prompt_tokens: 1, completion_tokens: 2, total_tokens: 4 },
    },
  ])
    assert.throws(() => acceptDeviceDecision(req, bad));
  const accepted = acceptDeviceDecision(req, {
    decision: { text: "ok", calls: [] },
    usage: { prompt_tokens: 5, completion_tokens: 2, total_tokens: 7 },
  });
  const pi = accepted.checkpoint.messages.at(-1).pi;
  assert.equal(pi.usage.totalTokens, 7);
  pi.content.push({ type: "thinking", thinking: "private" });
  assert.throws(() =>
    validateDeviceCheckpoint(accepted.checkpoint, definition),
  );
  await assert.rejects(trusted(req, undefined, AbortSignal.abort()));
  assert.equal(model.prompts.length, 0);
});

test("Pi uses isolated native project resources, retries a frozen request and disables host extensions", async (t) => {
  const { host, model, headers } = await setup(t);
  const root = await mkdtemp(join(await realpath(tmpdir()), "pi-isolation-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const start = async (name) => {
    const workspace = join(root, name);
    await mkdir(join(workspace, ".pi/prompts"), { recursive: true });
    await writeFile(join(workspace, "AGENTS.md"), "instructions-" + name);
    await writeFile(
      join(workspace, ".pi/prompts/review.md"),
      "review-" + name + " $1",
    );
    await mkdir(join(workspace, ".pi/extensions"));
    await writeFile(
      join(workspace, ".pi/extensions/untrusted.js"),
      "throw Error('forbidden')",
    );
    const work = copy(base);
    work.definition.tools = [
      {
        ...fileTool,
        name: "read",
        route: "local",
        metadata: { workspace: binding(workspace) },
      },
    ];
    work.input = "/review once";
    const original = modelWork(work, await host({ workspace })(work));
    await writeFile(join(workspace, "AGENTS.md"), "changed");
    await writeFile(join(workspace, ".pi/prompts/review.md"), "new template");
    assert.throws(() => projectDeviceWork(original));
    await host({ apiKey: "key-" + name })(original);
    const broken = copy(original);
    broken.checkpoint.piFiles["AGENTS.md"] = "tampered";
    await assert.rejects(host()(broken), /binding/);
    return original;
  };
  const [alpha] = await Promise.all(["alpha", "beta"].map(start));
  await host({ apiKey: "key-alpha" })(alpha);
  assert.equal(model.prompts.length, 3);
  for (const [i, prompt] of model.prompts.entries()) {
    const name = headers[i].split("-")[1];
    assert.ok(["alpha", "beta"].includes(name));
    assert.match(
      prompt.messages[0].content,
      new RegExp("instructions-" + name),
    );
    assert.equal(prompt.messages.at(-1).content, "review-" + name + " once");
    assert.doesNotMatch(
      JSON.stringify(prompt),
      /agentrt-pi-|node_modules|changed|new template|key-alpha|key-beta/,
    );
    assert.ok(
      !JSON.stringify(prompt).includes(name === "alpha" ? "beta" : "alpha"),
    );
  }
});

test("Pi compaction recovery before and after a committed response across SQLite restarts", async (t) => {
  const { host, model } = await setup(t);
  const dir = await mkdtemp(join(tmpdir(), "pi-resume-"));
  const definition = copy(base.definition);
  let rt,
    skew = 0,
    owner = 0;
  const restart = async () => {
    if (rt) {
      await rt.close();
      skew += 12000;
      owner++;
    }
    const db = await openDatabase(join(dir, "test.db"));
    rt = new DurableRuntime(
      {
        transact: (fn) =>
          db.transact((tx) => fn({ ...tx, now: tx.now + skew })),
        close: () => db.close(),
      },
      [definition],
      10000,
    );
  };
  await restart();
  t.after(async () => {
    await rt.close();
    await rm(dir, { recursive: true, force: true });
  });
  const session = (op, data = {}) =>
    rt.call({ kind: "user", tenant: "t", subject: "u" }, "session", op, {
      sessionId: "s",
      ...data,
    });
  const worker = (op, data) =>
    rt.call(
      { kind: "worker", tenant: "t", subject: "host-" + owner },
      "worker",
      op,
      data,
    );
  const claim = async () =>
    (await worker("claim", { harness: "pi", stateVersion: "1" })).work;
  const submit = async (input) =>
    (await session("submit", { input, requestId: randomUUID() })).turnId;
  const apply = async (work, change) =>
    (
      await worker("commit", {
        ...identity(work),
        operation: work.operation,
        commitId: randomUUID(),
        ...change,
      })
    ).work;
  await session("create");
  for (const input of ["old-record-".repeat(200), "recent"]) {
    await submit(input);
    const ready = await claim();
    const modelStep = await apply(ready, await host()(ready));
    const decide = await apply(modelStep, {
      ...(await host()(modelStep)),
      kind: "response",
    });
    await apply(decide, { kind: "decision" });
  }
  const turnId = await submit("latest");
  const ready = await claim();
  const preparation = await host({ maxHistoryBytes: 512 })(ready);
  assert.equal(preparation.purpose, "compaction");
  const before = await apply(ready, preparation);
  assert.throws(() => projectDeviceWork(before));
  assert.match(JSON.stringify(before.modelInput), /old-record-/);
  assert.doesNotMatch(JSON.stringify(before.modelInput), /recent|latest/);
  await restart();
  const resumed = await claim();
  assert.equal(resumed.turnId, turnId);
  assert.equal(resumed.operation.operationId, before.operation.operationId);
  assert.notEqual(resumed.runId, before.runId);
  assert.deepEqual(copy(resumed.modelInput), copy(before.modelInput));
  const events = [];
  const response = await host()(resumed, async (text) => events.push(text));
  assert.deepEqual(events, []);
  assert.equal(response.checkpoint.piSummary.covered, 2);
  assert.equal(
    response.checkpoint.piSummary.digest,
    resumed.modelInput.piCompaction.digest,
  );
  const saved = await apply(resumed, { ...response, kind: "response" });
  assert.equal(saved.phase, "decide");
  await restart();
  const replay = await claim();
  assert.equal(replay.phase, "decide");
  const next = await apply(replay, { kind: "decision" });
  assert.equal(next.phase, "ready");
  const finalStep = await apply(
    next,
    await host({ maxHistoryBytes: 512 })(next),
  );
  assert.equal(finalStep.phase, "model");
  assert.equal(finalStep.modelInput.piCompaction, undefined);
  assert.equal(finalStep.checkpoint.modelResult, undefined);
  const device = projectDeviceWork(finalStep);
  const messages = device.modelInput.messages;
  assert.match(messages[0].content, /Summary of earlier conversation.*\nHello/);
  assert.equal(messages[1].content, "recent");
  assert.equal(messages.at(-1).content, "latest");
  assert.doesNotMatch(JSON.stringify(device), /old-record-/);
  const { decision, usage } = await host()(device);
  const accepted = acceptDeviceDecision(finalStep, { decision, usage });
  await apply(finalStep, { ...accepted, kind: "decision" });
  assert.equal((await session("turn", { turnId })).status, "succeeded");
  const graph = await session("graph", { turnId });
  assert.deepEqual(graph.operations.map((o) => o.kind).sort(), [
    "compaction",
    "model",
  ]);
  assert.equal(model.prompts.length, 4);
});

test("Pi never exports protected bindings or accepts a forged tool from a device", async (t) => {
  const { host } = await setup(t);
  const work = copy(base);
  work.definition.tools = [
    fileTool,
    {
      ...fileTool,
      name: "internal",
      description: "private-name",
      credentialRef: "operator",
    },
  ];
  const request = modelWork(work, await host()(work));
  const portable = projectDeviceWork(request);
  assert.deepEqual(
    portable.modelInput.piTools.map((t) => t.name),
    ["read_file"],
  );
  assert.doesNotMatch(JSON.stringify(portable), /private-name|operator/);
  assert.throws(() =>
    acceptDeviceDecision(request, {
      decision: {
        text: "",
        calls: [{ name: "internal", args: {}, callId: "x" }],
      },
    }),
  );
  const corrupt = copy(request);
  corrupt.modelInput.piPrompt += " changed";
  await assert.rejects(host()(corrupt), /binding/);
  assert.throws(() => projectDeviceWork(corrupt), /input/);
});

test("Pi distinguishes rejected input from transient model failures without leaking provider details", async (t) => {
  const { host, model } = await setup(t);
  const worker = host();
  const work = modelWork(base, await worker(base));
  let status = 400;
  model.server.removeAllListeners("request");
  model.server.on("request", (req, res) => {
    req.resume();
    res.writeHead(status, { "content-type": "application/json" });
    res.end(
      JSON.stringify({ error: { message: "sensitive provider details" } }),
    );
  });
  for (status of [400, 401, 403, 404, 422]) {
    const failure = await worker(work);
    assert.equal(failure.kind, "fail");
    assert.equal(failure.retry, false);
    assert.doesNotMatch(failure.reason, /sensitive/);
  }
  for (status of [408, 429, 503])
    await assert.rejects(worker(work), /incomplete output/);
});
