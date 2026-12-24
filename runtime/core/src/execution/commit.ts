import { reserveAttempt } from "./task-budget.js";
import { beginProgramStep } from "./program.js";
import { publish } from "../shared/observable.js";
import {
  startModel,
  recordMaterials,
  budgetError,
  startWait,
  recordModel,
  applyOperation,
} from "./operations.js";
import { check, integer, id, obj, content, type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { NEVER, uuid, conflict, type Thread } from "../shared/records.js";
import { visible, publicCall, type Turn } from "./records.js";
import { saveTurn, saveCall, readCall, readCalls } from "./store.js";
import {
  finish,
  resolveCall,
  advance,
  release,
  canRetryLocal,
  uncertainLocal,
} from "./turn.js";
import { appendStep } from "./journal.js";
import { owns, workView } from "./scheduler.js";
import { decision, response, dispatch } from "./model.js";

export async function commit(c: Context, t: Turn, th: Thread, d: Data) {
  owns(c, t, d);
  if (c.actor.workerRole === "model")
    conflict(
      d.kind === "response" || d.kind === "fail",
      "model worker may only submit a model result",
    );
  conflict(t.revision === d.revision, "checkpoint changed");
  const kind = id(d.kind, "commit kind");
  if (d.operation !== undefined) {
    conflict(
      t.operation &&
        t.operation.operationId === d.operation?.operationId &&
        t.operation.stepId === d.operation.stepId &&
        t.operation.attemptId === d.operation.attemptId,
      "operation changed",
    );
  }
  if (t.phase === "decide")
    conflict(
      kind === "decision" &&
        d.decision === undefined &&
        d.rawResponse === undefined,
      "use the stored model response",
    );
  const step = beginProgramStep(c, th, t, d);
  if (step === "limit") {
    t.revision++;
    await finish(c, t, "failed", "Step limit exceeded");
    await appendStep(c, t, th, "fail", {
      commitId: d.commitId,
      revision: t.revision,
    });
    await saveTurn(c, t);
    return { revision: t.revision, status: t.status, work: null };
  }
  if (d.stateChange !== undefined) {
    conflict(
      c.actor.workerRole !== "model" &&
        ["wait", "dispatch", "prepare", "complete", "apply"].includes(kind),
      "cannot publish here",
    );
    await publish(
      c,
      t.participantOf?.turnId ?? t.turnId,
      t.participantOf?.threadId ?? t.threadId,
      d.stateChange,
    );
  }
  t.revision++;
  if (kind !== "fail" && kind !== "suspend") {
    t.recovery.consecutiveLostRuns = 0;
    t.recovery.lastProgressRevision = t.revision;
  }
  if (
    c.actor.workerRole !== "model" &&
    d.appState !== undefined &&
    kind !== "fail" &&
    kind !== "suspend" &&
    t.phase !== "decide"
  ) {
    th.appState = obj(d.appState);
    await c.saveThread(th);
  }
  if (
    t.phase === "ready" &&
    ["dispatch", "complete", "prepare", "wait"].includes(kind)
  ) {
    const consumed = d.consumed ?? [];
    check(
      Array.isArray(consumed) && consumed.length <= t.controls.length,
      "invalid controls",
    );
    conflict(
      consumed.every((rid, i) => rid === t.controls[i].requestId),
      "control order changed",
    );
    for (const control of t.controls.splice(0, consumed.length))
      await c.event(
        "control.applied",
        {
          requestId: control.requestId,
          action: control.action,
          subject: control.subject,
          input: control.sourceTurnId ? undefined : control.input,
          ...(control.sourceTurnId && { sourceTurnId: control.sourceTurnId }),
        },
        t,
      );
  }
  switch (kind) {
    case "complete":
    case "dispatch":
    case "prepare": {
      conflict(t.phase === "ready");
      const exhausted = budgetError(t);
      if (kind === "prepare" && exhausted) {
        await finish(c, t, "failed", exhausted);
        break;
      }
      if (kind !== "complete" && t.step >= (th.definition.maxSteps ?? 32)) {
        await finish(c, t, "failed", "Step limit exceeded");
        break;
      }
      t.checkpoint = obj(d.checkpoint);
      if (kind === "complete") {
        conflict(!t.controls.length, "unconsumed input");
        th.checkpoint = t.checkpoint;
        await c.saveThread(th);
        await finish(c, t, "succeeded", content(d.text));
        break;
      }
      if (kind === "dispatch") {
        t.stepId = uuid();
        t.step++;
        await dispatch(c, th, t, d.calls, { stepId: t.stepId });
        if (step) step.operations = [...t.pending];
        break;
      }
      t.phase = "model";
      t.continueAfterModel = d.continueAfterModel === true;
      // Service-side maintenance may consume private state. Only ordinary
      // inference is portable, never auxiliary compaction or program steps.
      if (t.placement?.harnessDevice)
        t.modelWorker =
          !t.continueAfterModel &&
          !step &&
          (!d.purpose || d.purpose === "inference");
      if (t.modelWorker) {
        t.attempt = 0;
        t.status = "queued";
        t.reason = "model_worker";
        t.due = c.now;
        release(t);
      } else {
        if (!(await reserveAttempt(c, t))) {
          await finish(c, t, "failed", "Task model budget or deadline reached");
          break;
        }
        t.attempt = 1;
        t.modelCalls++;
      }
      await startModel(
        c,
        th,
        t,
        d.modelInput === undefined ? undefined : obj(d.modelInput),
        d.purpose,
      );
      if (step) step.operations = [t.operation!.operationId];
      if (d.materials !== undefined) await recordMaterials(c, t, d.materials);
      break;
    }
    case "response":
      await response(c, th, t, d);
      if (t.modelWorker) {
        release(t);
        t.status = "queued";
        t.due = c.now;
        delete t.reason;
        await c.event("turn.resumed", visible(t), t);
      }
      break;
    case "decision":
      if (t.phase === "model") await response(c, th, t, d);
      await decision(c, th, t);
      break;
    case "local": {
      conflict(t.phase === "tools");
      check(Array.isArray(d.results) && d.results.length, "missing results");
      for (const result of d.results) {
        const call = await readCall(c, result.executionId);
        conflict(
          call.owner === t.runId &&
            call.turnId === t.turnId &&
            call.status === "running" &&
            call.binding.route === "local",
        );
        await resolveCall(
          c,
          t,
          call,
          result.failed ? "failed" : "succeeded",
          result.result ?? null,
          false,
        );
      }
      conflict(
        !(await readCalls(c, t)).some(
          (x) => x.owner === t.runId && x.status === "running",
        ),
        "incomplete local batch",
      );
      release(t);
      await advance(c, t);
      break;
    }
    case "apply": {
      conflict(t.phase === "apply");
      const batch = (await readCalls(c, t)).filter((x) =>
        t.pending.includes(x.executionId),
      );
      conflict(
        batch.length > 0 &&
          Array.isArray(d.resultIds) &&
          d.resultIds.length === batch.length &&
          batch.every(
            (x, i) => x.outcome && x.outcome.resultId === d.resultIds[i],
          ),
        "result identity changed",
      );
      t.checkpoint = obj(d.checkpoint);
      t.phase = "ready";
      t.pending = [];
      for (const call of batch)
        await applyOperation(
          c,
          t.turnId,
          call.executionId,
          call.outcome!.resultId,
        );
      t.applied.push(...d.resultIds);
      await c.event("tool.applied", { resultIds: d.resultIds }, t);
      if (batch.every((x) => x.binding.returnDirect)) {
        th.checkpoint = t.checkpoint;
        await c.saveThread(th);
        await finish(
          c,
          t,
          "succeeded",
          JSON.stringify(batch.map((x) => x.outcome?.result)),
        );
      }
      break;
    }
    case "wait": {
      conflict(t.phase === "ready");
      t.checkpoint = obj(d.checkpoint);
      t.waitKey = id(d.key);
      t.phase = "signal";
      t.wakeAt =
        step?.delayMs !== undefined
          ? c.now + step.delayMs
          : d.wakeAt == null
            ? undefined
            : integer(d.wakeAt, 0, NEVER);
      t.status = "waiting";
      t.due =
        !step?.timerOnly && t.signals.some((x) => x.key === t.waitKey)
          ? c.now
          : (t.wakeAt ?? NEVER);
      t.reason = "signal";
      await startWait(c, t);
      if (step) step.operations = [t.waitOperation!.operationId];
      release(t);
      await c.event(
        "turn.waiting",
        { ...t.waitOperation, key: t.waitKey, wakeAt: t.wakeAt },
        t,
      );
      break;
    }
    case "suspend": {
      conflict(t.phase === "ready", "only context preparation can suspend");
      release(t);
      t.status = "interrupted";
      t.due = NEVER;
      t.reason =
        d.reason === "program_changed" && t.program
          ? "program_changed"
          : "context_unavailable";
      await c.event("turn.interrupted", visible(t), t);
      break;
    }
    case "fail": {
      if (t.phase === "model") await recordModel(c, t, undefined, d.usage);
      const reason = content(d.reason, "reason", 4096);
      if (
        d.retry &&
        t.phase === "model" &&
        t.attempt < (th.definition.maxAttempts ?? 3)
      ) {
        t.status = "queued";
        t.due = c.now + Math.min(30000, 200 * 2 ** t.attempt);
        t.reason = "retry";
        release(t);
        await c.event("model.retry", { attempt: t.attempt, retryAt: t.due }, t);
      } else if (t.phase === "tools") {
        const call = (await readCalls(c, t)).find(
          (x) =>
            x.binding.route === "local" &&
            x.status === "running" &&
            x.owner === t.runId &&
            t.pending.includes(x.executionId),
        );
        conflict(call, "no active local tool");
        release(t);
        if (d.retry === true && canRetryLocal(call)) {
          t.status = "queued";
          t.reason = "retry";
          t.due = c.now + Math.min(30000, 200 * 2 ** call.iteration);
          call.retryAt = t.due;
          await saveCall(c, call);
          await c.event(
            "tool.retry",
            { ...publicCall(call), retryAt: t.due },
            t,
          );
        } else {
          await uncertainLocal(
            c,
            t,
            call,
            "local execution did not return a receipt",
          );
          await advance(c, t);
        }
      } else if (t.phase === "apply") {
        t.status = "interrupted";
        t.reason = reason;
        t.due = NEVER;
        release(t);
        await c.event("turn.interrupted", visible(t), t);
      } else await finish(c, t, "failed", reason);
      break;
    }
    default:
      check(false, "invalid commit kind");
  }
  if (t.status === "running") {
    t.deadline = c.now + integer(d.leaseMs, 1000, 300000);
    t.due = t.deadline;
  }
  await appendStep(c, t, th, kind, {
    commitId: d.commitId,
    stepId: t.stepId,
    operationId: t.operation?.operationId ?? d.operation?.operationId,
    usage: d.usage,
    attempt: t.attempt,
    revision: t.revision,
  });
  await saveTurn(c, t);
  const work = t.status === "running" ? await workView(c, th, t) : null;
  return { revision: t.revision, status: t.status, work };
}
