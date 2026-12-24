import {
  id,
  check,
  integer,
  type Data,
  type OperationView,
  type OperationStatus,
  type OperationRef,
  type AttemptView,
  type Meter,
} from "@agentrt/protocol";
import type { Context } from "../shared/context.js";
import { hash, conflict, uuid, type Thread } from "../shared/records.js";
import { toolRecovery, type Turn, type Call } from "./records.js";

// Only the public descriptor and the attempts can be projected into a session.
// The input and receipt belong to the execution domain.
type Descriptor = Omit<OperationView, "attempts">;
interface Entry {
  view: Descriptor;
  ordinal: number;
  input: Data;
  fingerprint: string;
  result?: Data;
  resultHash?: string;
}
function create(
  c: Context,
  fields: Omit<Descriptor, "createdAt" | "updatedAt">,
  input: Data,
): Entry {
  return {
    view: { ...fields, createdAt: c.now, updatedAt: c.now },
    ordinal: 0,
    input,
    fingerprint: hash(input),
  };
}
async function save(c: Context, e: Entry) {
  const v = e.view;
  v.updatedAt = c.now;
  await c.tx.exec(
    `INSERT INTO agentrt_operations(tenant,sid,turn_id,op_id,seq,kind,status,payload) VALUES(?,?,?,?,?,?,?,?)
 ON CONFLICT(tenant,sid,turn_id,op_id) DO UPDATE SET status=excluded.status,payload=excluded.payload`,
    ...c.sk,
    v.turnId,
    v.operationId,
    c.seq,
    v.kind,
    v.status,
    JSON.stringify(e),
  );
}
async function read(c: Context, turnId: string, opId: string): Promise<Entry> {
  const row = await c.tx.one(
    "SELECT payload FROM agentrt_operations WHERE tenant=? AND sid=? AND turn_id=? AND op_id=?",
    ...c.sk,
    turnId,
    opId,
  );
  conflict(row, "missing operation");
  return verified(row.payload, turnId, opId);
}
function verified(payload: string, turnId: string, opId: string): Entry {
  const e: Entry = JSON.parse(payload);
  conflict(
    e.view.operationId === opId &&
      e.view.turnId === turnId &&
      hash(e.input) === e.fingerprint &&
      (!e.result || hash(e.result) === e.resultHash),
    "operation integrity failure",
  );
  return e;
}
// Read only at program boundaries. A single ordered batch avoids a storage
// round trip per replayed action. Never send raw provider responses to the SDK.
export async function programOperations(c: Context, t: Turn) {
  const rows = await c.tx.rows(
    "SELECT op_id,payload FROM agentrt_operations WHERE tenant=? AND sid=? AND turn_id=?",
    ...c.sk,
    t.turnId,
  );
  const entries = new Map<string, string>(
    rows.map((row) => [row.op_id, row.payload]),
  );
  return (id: string) => {
    const raw = entries.get(id);
    conflict(raw, "missing program operation");
    let e: Entry;
    try {
      e = verified(raw, t.turnId, id);
    } catch {
      conflict(false, "invalid program operation");
    }
    conflict(
      e.result && e.view.appliedAt !== undefined,
      "program operation not applied",
    );
    return { input: e.input, view: e.view, result: e.result };
  };
}
async function endAttempt(
  c: Context,
  e: Entry,
  status: AttemptView["status"],
  usage?: Meter,
) {
  if (!e.ordinal) return;
  const keys = [...c.sk, e.view.turnId, e.view.operationId, e.ordinal];
  const row = await c.tx.one(
    "SELECT payload FROM agentrt_attempts WHERE tenant=? AND sid=? AND turn_id=? AND op_id=? AND ordinal=?",
    ...keys,
  );
  conflict(row, "missing attempt");
  const a: AttemptView = JSON.parse(row.payload);
  if (a.endedAt !== undefined) return;
  a.endedAt = c.now;
  a.status = status;
  a.usage = usage;
  if (usage) {
    const price = e.input.definition?.prices;
    if (price && usage.costMicros === undefined) {
      usage.costMicros = Number(
        (BigInt(usage.input) * BigInt(price.inputMicrosPerMillion) +
          BigInt(usage.output) * BigInt(price.outputMicrosPerMillion) +
          999999n) /
          1000000n,
      );
    }
    await c.tx.exec(
      "INSERT INTO agentrt_metering(tenant,sid,attempt_id,input_tokens,output_tokens,cost_micros) VALUES(?,?,?,?,?,?)",
      ...c.sk,
      a.attemptId,
      usage.input,
      usage.output,
      usage.costMicros ?? null,
    );
  }
  await c.tx.exec(
    "UPDATE agentrt_attempts SET payload=? WHERE tenant=? AND sid=? AND turn_id=? AND op_id=? AND ordinal=?",
    JSON.stringify(a),
    ...keys,
  );
}
async function begin(c: Context, e: Entry, runId: string, action: string) {
  await endAttempt(c, e, "lost");
  const a: AttemptView = {
    number: ++e.ordinal,
    attemptId: uuid(),
    runId,
    action,
    status: "running",
    startedAt: c.now,
  };
  e.view.attemptId = a.attemptId;
  e.view.status = "running";
  await c.tx.exec(
    "INSERT INTO agentrt_attempts(tenant,sid,turn_id,op_id,ordinal,attempt_id,run_id,payload) VALUES(?,?,?,?,?,?,?,?)",
    ...c.sk,
    e.view.turnId,
    e.view.operationId,
    a.number,
    a.attemptId,
    runId,
    JSON.stringify(a),
  );
  return a.attemptId;
}
function complete(e: Entry, result: Data, resultId: string = uuid()) {
  conflict(!e.view.resultId, "operation already settled");
  e.result = result;
  e.resultHash = hash(result);
  e.view.resultId = resultId;
}
export function budgetError(t: Turn) {
  if (t.maxModelCalls !== undefined && t.modelCalls >= t.maxModelCalls)
    return "Model call budget exhausted";
  if (
    t.maxTokensPerTurn !== undefined &&
    (t.tokens?.input ?? 0) + (t.tokens?.output ?? 0) >= t.maxTokensPerTurn
  )
    return "Token budget exhausted";
}
export async function startModel(
  c: Context,
  th: Thread,
  t: Turn,
  input?: Data,
  purpose?: string,
) {
  const context = {
    definition: th.definition,
    checkpoint: t.checkpoint,
    input: t.input,
    subject: t.subject,
    business: t.business,
    appState: th.appState,
  };
  let e: Entry;
  if (!t.operation) {
    t.stepId = uuid();
    t.operation = { stepId: t.stepId, operationId: uuid() };
    e = create(
      c,
      {
        ...t.operation,
        turnId: t.turnId,
        name: th.definition.model ?? "model",
        kind: purpose === "compaction" ? "compaction" : "model",
        status: "scheduled",
      },
      { ...context, modelInput: input ?? t.checkpoint },
    );
  } else {
    e = await read(c, t.turnId, t.operation.operationId);
    conflict(
      !e.result &&
        e.fingerprint === hash({ ...context, modelInput: e.input.modelInput }),
      "model input changed",
    );
  }
  if (!t.attempt) {
    await save(c, e);
    await c.event("model.scheduled", { ...t.operation, step: t.step + 1 }, t);
    return;
  }
  t.operation.attemptId = await begin(c, e, t.runId!, "infer");
  await save(c, e);
  await c.event(
    "model.started",
    { ...t.operation, step: t.step + 1, attempt: t.attempt },
    t,
  );
}
export function meter(raw?: Data): Meter | undefined {
  if (!raw) return;
  const input =
    raw.input ?? raw.prompt_tokens ?? raw.input_tokens ?? raw.promptTokens;
  const output =
    raw.output ??
    raw.completion_tokens ??
    raw.output_tokens ??
    raw.completionTokens;
  if (
    input === undefined &&
    output === undefined &&
    raw.costMicros === undefined
  )
    return;
  return {
    input: integer(input ?? 0, 0, 1000000000),
    output: integer(output ?? 0, 0, 1000000000),
    costMicros:
      raw.costMicros === undefined
        ? undefined
        : integer(raw.costMicros, 0, 1000000000000),
  };
}
export async function recordModel(
  c: Context,
  t: Turn,
  result: Data | undefined,
  raw?: Data,
) {
  const e = await read(c, t.turnId, t.operation!.operationId);
  conflict(
    !e.result && e.view.attemptId === t.operation?.attemptId,
    "model attempt changed",
  );
  const usage = meter(raw);
  e.view.status = result ? "succeeded" : "failed";
  await endAttempt(c, e, e.view.status, usage);
  if (usage) {
    t.tokens ??= { input: 0, output: 0 };
    t.tokens.input += usage.input;
    t.tokens.output += usage.output;
    t.meteredAttempts = (t.meteredAttempts ?? 0) + 1;
    if (usage.costMicros !== undefined)
      t.modelCostMicros = (t.modelCostMicros ?? 0) + usage.costMicros;
  }
  if (result) complete(e, result);
  await save(c, e);
  if (result)
    await c.event(
      "model.response",
      { ...t.operation, resultId: e.view.resultId, usage },
      t,
    );
}
export async function applyOperation(
  c: Context,
  turnId: string,
  opId: string,
  resultId?: string,
) {
  const e = await read(c, turnId, opId);
  conflict(
    e.result &&
      e.view.appliedAt === undefined &&
      (!resultId || resultId === e.view.resultId),
    "result identity changed",
  );
  e.view.appliedAt = c.now;
  await save(c, e);
  return e.result;
}
export async function syncCall(c: Context, call: Call, first: boolean) {
  const {
    executionId: operationId,
    turnId,
    stepId,
    parentOperationId,
    callId,
    name,
  } = call;
  const e = first
    ? create(
        c,
        {
          operationId,
          turnId,
          stepId,
          parentOperationId,
          callId,
          name,
          kind:
            call.binding.route === "delegate"
              ? "delegate"
              : call.binding.activity
                ? "activity"
                : "tool",
          status: "scheduled",
        },
        { binding: call.binding, args: call.args },
      )
    : await read(c, turnId, operationId);
  if (call.iteration > e.ordinal) {
    conflict(call.iteration === e.ordinal + 1);
    call.attemptId = await begin(
      c,
      e,
      call.runId,
      call.cancel ? "cancel" : call.iteration === 1 ? "start" : "recover",
    );
  }
  const state: OperationStatus =
    call.status === "approval"
      ? "waiting"
      : call.status === "pending" || call.retryAt !== undefined
        ? "scheduled"
        : call.status === "running" && !call.owner
          ? "waiting"
          : call.status;
  e.view.status = state;
  e.view.toolRecovery = toolRecovery(call);
  if (state !== "running")
    await endAttempt(
      c,
      e,
      call.retryAt !== undefined ? "failed" : state,
      call.usage,
    );
  if (call.outcome && !e.result)
    complete(e, call.outcome, call.outcome.resultId);
  await save(c, e);
}
export async function startWait(c: Context, t: Turn) {
  const ref: OperationRef = { stepId: uuid(), operationId: uuid() };
  t.waitOperation = ref;
  const e = create(
    c,
    {
      ...ref,
      kind: t.wakeAt === undefined ? "interaction" : "timer",
      name: t.waitKey!,
      turnId: t.turnId,
      status: "waiting",
    },
    { key: t.waitKey, wakeAt: t.wakeAt },
  );
  await save(c, e);
}
export async function endWait(c: Context, t: Turn, signal?: Data) {
  if (!t.waitOperation) return;
  const e = await read(c, t.turnId, t.waitOperation.operationId);
  e.view.status = signal ? "succeeded" : "canceled";
  if (signal) {
    complete(e, signal);
    e.view.appliedAt = c.now;
  }
  await save(c, e);
  delete t.waitOperation;
}
export async function closeOpen(
  c: Context,
  t: Turn,
  status: "failed" | "canceled",
) {
  await endWait(c, t);
  if (!t.operation) return;
  const e = await read(c, t.turnId, t.operation.operationId);
  if (!e.result) {
    e.view.status = status;
    await endAttempt(c, e, status);
    await save(c, e);
  }
}
export async function operationViews(c: Context, turnId: string) {
  const ops = new Map<string, OperationView>();
  for (const row of await c.tx.rows(
    "SELECT payload FROM agentrt_operations WHERE tenant=? AND sid=? AND turn_id=? ORDER BY seq,op_id",
    ...c.sk,
    turnId,
  )) {
    const { view }: Entry = JSON.parse(row.payload);
    ops.set(view.operationId, { ...view, attempts: [] });
  }
  for (const row of await c.tx.rows(
    "SELECT op_id,payload FROM agentrt_attempts WHERE tenant=? AND sid=? AND turn_id=? ORDER BY op_id,ordinal",
    ...c.sk,
    turnId,
  )) {
    ops.get(row.op_id)?.attempts.push(JSON.parse(row.payload));
  }
  return Array.from(ops.values());
}

export async function requestInput(c: Context, t: Turn) {
  const e = await read(c, t.turnId, t.operation!.operationId);
  return e.input.modelInput;
}

export async function recordMaterials(c: Context, t: Turn, materials: Data[]) {
  check(
    Array.isArray(materials) && materials.length <= 512,
    "invalid documents",
  );
  if (!materials.length) return;
  for (const m of materials)
    check(
      typeof m?.name === "string" &&
        (typeof m.content === "string" ||
          Array.isArray(m.items) ||
          typeof m.version === "string"),
      "unversioned retrieval",
    );
  const e = create(
    c,
    {
      turnId: t.turnId,
      stepId: t.stepId!,
      operationId: uuid(),
      kind: "retrieval",
      name: "context",
      parentOperationId: t.operation!.operationId,
      status: "succeeded",
    },
    { sources: materials.map((x) => ({ name: x.name, version: x.version })) },
  );
  complete(e, { materials });
  e.view.appliedAt = c.now;
  await save(c, e);
  await c.event(
    "context.recorded",
    {
      stepId: t.stepId,
      operationId: e.view.operationId,
      count: materials.length,
    },
    t,
  );
}

// Optional, strictly ordered stages for a tool or a before/after hook. The caller
// must inspect an unfinished external effect with its original operation key.
export async function stage(c: Context, call: Call, d: Data) {
  const index = integer(d.index, 0, 127);
  const stages = (call.stages ??= []);
  const name = id(d.name, "stage");
  const input = {
    name,
    input: d.input ?? null,
    subject: call.subject,
    binding: call.binding,
  };
  let current = stages[index];
  if (!current) {
    conflict(
      d.action === "begin" &&
        index === stages.length &&
        (!index || stages[index - 1].done),
      "stage out of order",
    );
    current = { id: uuid(), name, iteration: call.iteration, done: false };
    stages.push(current);
    const e = create(
      c,
      {
        kind: "activity",
        name,
        turnId: call.turnId,
        stepId: call.stepId,
        operationId: current.id,
        parentOperationId: call.executionId,
        status: "scheduled",
      },
      input,
    );
    await begin(c, e, call.runId, "start");
    await save(c, e);
    return { operationId: current.id, action: "start" };
  }
  const e = await read(c, call.turnId, current.id);
  conflict(e.fingerprint === hash(input), "stage input changed");
  if (d.action === "complete") {
    conflict(
      !current.done &&
        d.operationId === current.id &&
        current.iteration === call.iteration,
      "stage lease changed",
    );
    current.done = true;
    e.view.status = "succeeded";
    e.view.appliedAt = c.now;
    complete(e, { value: d.result ?? null });
    await endAttempt(c, e, "succeeded", meter(d.usage));
    await save(c, e);
  } else check(d.action === "begin", "invalid stage transition");
  if (current.done)
    return {
      operationId: current.id,
      action: "reuse",
      result: e.result!.value,
      resultId: e.view.resultId,
    };
  if (current.iteration !== call.iteration) {
    current.iteration = call.iteration;
    await begin(c, e, call.runId, "recover");
    await save(c, e);
  }
  return { operationId: current.id, action: "recover" };
}
