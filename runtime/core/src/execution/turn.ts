import { closeOpen } from "./operations.js";
import { integer, obj, content, type Data, type Json } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { NEVER, uuid, conflict, hash, type Thread } from "../shared/records.js";
import {
  terminal,
  publicCall,
  visible,
  type Turn,
  type Call,
} from "./records.js";
import { settle } from "./checkpoints.js";
import { saveTurn, saveCall, readTurn, readCall, readCalls } from "./store.js";

export async function enqueue(
  c: Context,
  th: Thread,
  input: string,
  business: Data,
  subject: string,
  parent?: Turn["parent"],
  expiresAt?: number,
  maxModelCalls?: number,
  reservedId?: string,
  maxTokensPerTurn?: number,
  options?: {
    handler?: string;
    participantOf?: Turn["participantOf"];
    taskBudget?: Turn["taskBudget"];
  },
) {
  conflict(!c.session.closed && !th.closed, "closed");
  const placement =
    th.threadId === "main" && subject === c.session.owner && !parent
      ? c.session.placement
      : undefined;
  const t: Turn = {
    ...(placement && { placement }),
    turnId: reservedId ?? uuid(),
    traceparent:
      c.tx.traceparent ??
      `00-${uuid().replaceAll("-", "")}-${uuid().replaceAll("-", "").slice(0, 16)}-01`,
    messageId: uuid(),
    inputRevision: 1,
    ...options,
    threadId: th.threadId,
    ordinal: c.seq + 1,
    subject,
    input: content(input),
    business: obj(business),
    modelWorker:
      !!placement?.harnessDevice || th.definition.modelExecution === "worker",
    parent,
    status: "queued",
    phase: "ready",
    revision: 0,
    recovery: {
      consecutiveLostRuns: 0,
      maxLostRuns: th.definition.maxLostRuns ?? 3,
      lastProgressRevision: 0,
    },
    due: c.now,
    epoch: 0,
    deadline: 0,
    step: 0,
    attempt: 0,
    modelCalls: 0,
    checkpoint: {},
    pending: [],
    controls: [],
    signals: [],
    applied: [],
    createdAt: c.now,
    updatedAt: c.now,
  };
  if (maxModelCalls !== undefined)
    t.maxModelCalls = integer(maxModelCalls, 1, 1000);
  const cap = th.definition.maxTokensPerTurn;
  if (maxTokensPerTurn !== undefined || cap !== undefined)
    t.maxTokensPerTurn = integer(maxTokensPerTurn ?? cap, 1, cap ?? 1000000000);
  if (expiresAt !== undefined) {
    t.expiresAt = integer(expiresAt, c.now + 1, NEVER - 1);
    await c.tx.exec(
      "INSERT INTO agentrt_deadlines(tenant,sid,turn_id,due) VALUES(?,?,?,?)",
      ...c.sk,
      t.turnId,
      t.expiresAt,
    );
  }
  if (t.parent)
    await c.tx.exec(
      "INSERT INTO agentrt_jobs(tenant,sid,turn_id,parent_id,mode,exec_id) VALUES(?,?,?,?,?,?)",
      ...c.sk,
      t.turnId,
      t.parent.turnId,
      t.parent.mode,
      t.parent.executionId,
    );
  await saveTurn(c, t, th);
  await c.event("turn.accepted", visible(t), t);
  return t;
}
export function release(t: Turn) {
  delete t.worker;
  delete t.instanceId;
  t.deadline = 0;
}
export async function finish(
  c: Context,
  t: Turn,
  status: "succeeded" | "failed" | "canceled",
  output?: string,
) {
  conflict(!terminal(t));
  if (t.participants?.length) {
    release(t);
    t.deferred = { status, output };
    t.phase = "final";
    t.due = NEVER;
    t.status = status === "canceled" ? "canceling" : "waiting";
    t.reason = "participants";
    await saveTurn(c, t);
    await c.event("turn.waiting", visible(t), t);
    return;
  }
  if (status === "succeeded" && t.participantFailure) {
    status = "failed";
    output = "A participant did not complete";
  }
  if (status !== "succeeded") await closeOpen(c, t, status);
  if (t.expiresAt || t.placement)
    await c.tx.exec(
      "DELETE FROM agentrt_deadlines WHERE tenant=? AND sid=? AND turn_id=?",
      ...c.sk,
      t.turnId,
    );
  t.status = status;
  t.due = NEVER;
  t.output = output;
  delete t.reason;
  release(t);
  await saveTurn(c, t);
  await c.event("turn." + status, visible(t), t);
  await settle(c, t);
  if (t.participantOf) {
    const parent = await readTurn(c, t.participantOf.turnId);
    parent.participants = parent.participants?.filter((x) => x !== t.turnId);
    if (status !== "succeeded") parent.participantFailure = true;
    await c.event(
      "participant.finished",
      { participantId: t.turnId, messageId: t.messageId, status },
      parent,
    );
    if (
      !parent.participants?.length &&
      parent.deferred &&
      parent.status !== "paused"
    ) {
      const final = parent.deferred;
      delete parent.deferred;
      await finish(c, parent, final.status, final.output);
    } else await saveTurn(c, parent);
  }
  if (t.parent) {
    const link = t.parent;
    const parent = await readTurn(c, link.turnId);
    await c.event(
      "job.finished",
      {
        jobId: t.turnId,
        threadId: t.threadId,
        executionId: link.executionId,
        status,
        mode: link.mode,
      },
      parent,
    );
    if (link.mode === "detached") return;
    if (link.mode === "background") {
      const th = await c.thread(parent.threadId);
      if (
        !th.closed &&
        !c.session.closed &&
        !["canceled", "canceling"].includes(parent.status)
      ) {
        await enqueue(
          c,
          th,
          "Background task " +
            t.turnId +
            " (" +
            status +
            "): " +
            (output ?? "").slice(0, 100000),
          { sourceTurnId: t.turnId },
          t.subject,
        );
      } else
        await c.event(
          "delegate.undelivered",
          { childTurnId: t.turnId },
          parent,
        );
    } else {
      const call = await readCall(c, link.executionId);
      if (!call.outcome)
        await resolveCall(c, parent, call, status, {
          turnId: t.turnId,
          output: output ?? null,
        });
    }
  }
}
export function canRetryLocal(call: Call) {
  return (
    call.binding.idempotent === true &&
    call.iteration < (call.binding.maxAttempts ?? 3)
  );
}

export async function uncertainLocal(
  c: Context,
  t: Turn,
  call: Call,
  reason: string,
) {
  call.status = "unknown";
  delete call.retryAt;
  call.reason = reason;
  await saveCall(c, call);
  await c.event("tool.unknown", publicCall(call), t);
}

export async function advance(c: Context, t: Turn) {
  if (terminal(t) || (t.worker && t.phase === "tools")) return;
  const all = await readCalls(c, t);
  const pending = all.filter((x) => t.pending.includes(x.executionId));
  const unfinished = pending.filter((x) => !x.outcome);
  if (t.status === "canceling") {
    if (!unfinished.length) return finish(c, t, "canceled");
    t.due = NEVER;
    t.reason = "cancel_pending";
  } else if (t.phase === "tools") {
    if (!unfinished.length) t.phase = "apply";
    if (t.status !== "paused") {
      const local = unfinished.some(
        (x) =>
          x.binding.route === "local" &&
          ["pending", "running"].includes(x.status),
      );
      const blocked = unfinished.some(
        (x) => x.binding.route === "local" && x.status === "unknown",
      );
      if (!unfinished.length || (local && !blocked)) {
        t.status = "queued";
        delete t.reason;
        t.due = c.now;
      } else {
        t.status = "waiting";
        t.due = NEVER;
        t.reason = unfinished.some((x) => x.status === "unknown")
          ? "reconcile"
          : unfinished.some((x) => x.status === "approval")
            ? "approval"
            : "tool";
      }
    }
  }
  await saveTurn(c, t);
  await c.event("turn.state", visible(t), t);
}
export async function resolveCall(
  c: Context,
  t: Turn,
  call: Call,
  status: "succeeded" | "failed" | "canceled",
  result: Json,
  notify = true,
) {
  conflict(!call.outcome, "already completed");
  t.recovery.consecutiveLostRuns = 0;
  call.due = NEVER;
  call.status = status;
  call.deadline = 0;
  delete call.reason;
  delete call.retryAt;
  delete call.observationFailures;
  call.outcome = {
    executionId: call.executionId,
    callId: call.callId,
    name: call.name,
    result,
    failed: status !== "succeeded",
    resultId: uuid(),
  };
  await saveCall(c, call);
  await c.event("tool." + status, publicCall(call), t);
  if (notify) await advance(c, t);
}
export async function launch(c: Context, t: Turn, call: Call) {
  const binding = call.binding;
  call.status = "pending";
  call.due = ["connector", "hands"].includes(binding.route) ? c.now : NEVER;
  if (binding.route === "callback") call.interactionId = uuid();
  if (binding.route === "delegate") {
    const th = await c.thread(t.threadId);
    const depth = Number(th.parent?.depth ?? 0) + 1;
    const delegated = (await readCalls(c, t)).filter(
      (x) => x.binding.route === "delegate",
    ).length;
    const active = await c.tx.rows(
      "SELECT payload FROM agentrt_turns WHERE tenant=? AND sid=? AND active=1",
      ...c.sk,
    );
    const children = active.filter(
      (row) => JSON.parse(row.payload).parent,
    ).length;
    if (
      depth > 4 ||
      delegated > (th.definition.maxDelegates ?? 8) ||
      children >= (th.definition.maxConcurrentDelegates ?? 4) ||
      t.business.sourceTurnId
    ) {
      return resolveCall(
        c,
        t,
        call,
        "failed",
        { error: "Delegation budget reached" },
        false,
      );
    }
    const mode =
      call.args.detached === true
        ? "detached"
        : call.args.background === true
          ? "background"
          : "wait";
    const key = call.args.agentKey;
    if (
      (mode === "detached" && !binding.allowDetached) ||
      (key !== undefined &&
        (!binding.persistentDelegate ||
          typeof key !== "string" ||
          !key.trim() ||
          key.length > 128))
    )
      return resolveCall(
        c,
        t,
        call,
        "failed",
        { error: "Delegation mode not authorized" },
        false,
      );
    const tid = key
      ? "sub." + hash([th.threadId, call.subject, binding.name, key])
      : uuid();
    const existing =
      key &&
      (await c.tx.one(
        "SELECT payload FROM agentrt_threads WHERE tenant=? AND sid=? AND tid=?",
        ...c.sk,
        tid,
      ));
    const child: Thread = existing
      ? JSON.parse(existing.payload)
      : {
          definition: {
            ...th.definition,
            tools: th.definition.tools.filter(
              (x) =>
                x.route !== "delegate" &&
                (
                  (th.definition.metadata?.delegatedTools ?? []) as string[]
                ).includes(x.name),
            ),
          },
          threadId: tid,
          closed: false,
          epoch: 0,
          checkpoint: {},
          appState: {},
          parent: {
            turnId: t.turnId,
            executionId: call.executionId,
            depth,
            delegateKey: key,
          },
        };
    if (!existing) await c.saveThread(child, true);
    else if (child.closed || child.parent?.delegateKey !== key)
      return resolveCall(
        c,
        t,
        call,
        "failed",
        { error: "Invalid delegate binding" },
        false,
      );
    const sub = await enqueue(
      c,
      child,
      content(call.args.task, "task"),
      { parent: t.turnId },
      t.subject,
      { turnId: t.turnId, executionId: call.executionId, mode },
      mode === "detached" ? undefined : t.expiresAt,
    );
    call.handle = sub.turnId;
    call.delegateMode = mode;
    await c.event(
      "job.created",
      { jobId: sub.turnId, threadId: tid, executionId: call.executionId, mode },
      t,
    );
    if (mode === "background" || mode === "detached")
      return resolveCall(
        c,
        t,
        call,
        "succeeded",
        { delegated: sub.turnId },
        false,
      );
    call.status = "running";
  }
  await saveCall(c, call);
  await c.event("tool.dispatched", publicCall(call), t);
}
