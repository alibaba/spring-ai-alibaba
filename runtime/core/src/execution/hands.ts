import { presence, instanceSlot } from "./instances.js";
import { currentDispatch, directed } from "./dispatch.js";
import { meter, stage } from "./operations.js";
import {
  check,
  integer,
  id,
  content,
  type Data,
  type Principal,
} from "@agentrt/protocol";
import { Context, type RuntimeTransaction } from "../shared/context.js";
import { NEVER, conflict, allow, hash } from "../shared/records.js";
import { publicCall, type Call } from "./records.js";
import { saveCall, readTurn, readCall } from "./store.js";
import { resolveCall, advance } from "./turn.js";
import { cancel } from "./control.js";

async function next(
  tx: RuntimeTransaction,
  p: Principal,
  route: string,
  target: string,
  lease: number,
  d: Data,
) {
  const targeted = directed(d, p.dispatch === "rocketmq", "executionId");
  if (!(await instanceSlot(tx, p, d))) return { unavailable: true };
  const row = await tx.one(
    `SELECT a.sid,a.exec_id FROM agentrt_calls a
   JOIN agentrt_sessions s ON a.tenant=s.tenant AND a.sid=s.sid
   JOIN agentrt_turns t ON a.tenant=t.tenant AND a.sid=t.sid AND a.turn_id=t.turn_id
   WHERE a.tenant=? AND a.route=? AND a.target=? AND a.due<=? AND t.active=1
     AND (t.status NOT IN ('paused','interrupted') OR a.status='running')
   ${targeted ? "AND a.sid=? AND a.exec_id=?" : ""}
   ORDER BY a.due LIMIT 1` +
      (tx.pg ? " FOR UPDATE OF s" + (targeted ? "" : " SKIP LOCKED") : ""),
    p.tenant,
    route,
    target,
    tx.now,
    ...(targeted ? [d.sessionId, d.executionId] : []),
  );
  if (!row) return {};
  const c = await Context.open(tx, p, row.sid);
  const call = await readCall(c, row.exec_id);
  if (call.due > c.now || call.outcome) return {};
  if (
    !(await currentDispatch(
      c,
      call.cancel ? "hands-controls" : "hands-commands",
      row.exec_id,
      d,
    ))
  )
    return {};
  const t = await readTurn(c, call.turnId);
  if (t.expiresAt && t.expiresAt <= c.now && t.status !== "canceling") {
    await c.event("turn.expired", { expiresAt: t.expiresAt }, t);
    await cancel(c, t);
    return {};
  }
  // Existing external effects still need observation or cancellation after revocation.
  if (!call.iteration && !call.cancel && c.permit() === "expired") {
    call.due = c.now + 1000;
    await saveCall(c, call);
    return {};
  }
  if (
    call.status === "pending" &&
    ((!call.iteration && !call.cancel && c.permit() === "revoked") ||
      !(await c.canRun(t.subject)))
  ) {
    await resolveCall(c, t, call, "failed", { error: "permission revoked" });
    return {};
  }
  if (p.owner && p.owner !== call.subject) {
    if (!call.iteration)
      await resolveCall(c, t, call, "failed", {
        error: "personal device owner required",
      });
    else {
      call.status = "unknown";
      call.due = NEVER;
      call.reason = "device ownership changed";
      await saveCall(c, call);
      await c.event("tool.unknown", publicCall(call), t);
      await advance(c, t);
    }
    return {};
  }
  const wasDeferred = call.reason === "workspace_unavailable";
  if (call.binding.manifest) {
    const device = await tx.one(
      "SELECT payload FROM agentrt_devices WHERE tenant=? AND target=? AND subject=? AND expires>?",
      p.tenant,
      target,
      p.subject,
      tx.now,
    );
    const state = device && JSON.parse(device.payload);
    if (
      !state ||
      state.workspace !== call.binding.workspace ||
      state.manifest !== call.binding.manifest ||
      !state.tools.includes(call.name)
    ) {
      call.due = c.now + 1000;
      if (call.reason !== "workspace_unavailable") {
        call.reason = "workspace_unavailable";
        await c.event("tool.deferred", publicCall(call), t);
      }
      await saveCall(c, call);
      return {};
    }
    delete call.reason;
  }
  // A lost claim without admission cannot have started an effect. Preserve
  // monotonically increasing iterations so a late claimant remains fenced.
  const action = call.cancel
    ? "cancel"
    : call.iteration && call.deviceAdmitted !== false
      ? "recover"
      : "start";
  call.status = "running";
  call.owner = p.subject;
  if (p.dispatch === "rocketmq") call.instanceId = id(d.instanceId);
  else delete call.instanceId;
  call.leaseAction = action;
  call.iteration++;
  delete call.usage;
  call.deadline = call.due = c.now + lease;
  await saveCall(c, call);
  if (action === "start" || wasDeferred)
    await c.event("tool.started", publicCall(call), t);
  return {
    job: {
      ...publicCall(call),
      sessionId: c.sid,
      action,
      target,
      iteration: call.iteration,
      binding: call.binding,
      args: call.args,
      handle: call.handle,
      subject: call.subject,
      deadline: call.deadline,
    },
  };
}
export async function observe(c: Context, call: Call, d: Data) {
  const t = await readTurn(c, call.turnId);
  if (d.handle) {
    const handle = content(d.handle, "handle", 2048);
    conflict(
      !call.handle || handle === call.handle,
      "operation identity changed",
    );
    call.handle = handle;
  }
  const wasChecking = !!call.observationFailures;
  if (d.status === "unavailable") {
    // A long-running job can report progress for hours. Successful observations
    // never consume the consecutive transport failure budget.
    const failures = (call.observationFailures ?? 0) + 1;
    call.observationFailures = failures;
    d =
      failures < 5
        ? { status: "running", retryAfter: 250 * 2 ** (failures - 1) }
        : {
            status: "unknown",
            reason: "Provider could not verify original operation",
          };
  } else delete call.observationFailures;
  call.usage = meter(d.usage);
  switch (d.status) {
    case "running": {
      call.due =
        call.cancel && call.leaseAction !== "cancel"
          ? c.now
          : c.now + integer(d.retryAfter ?? 1000, 50, 3600000);
      call.deadline = 0;
      delete call.owner;
      await saveCall(c, call);
      if (call.observationFailures)
        await c.event(
          "tool.observation_failed",
          { ...publicCall(call), failures: call.observationFailures },
          t,
        );
      else if (wasChecking)
        await c.event("tool.observation_resumed", publicCall(call), t);
      break;
    }
    case "unknown": {
      call.status = "unknown";
      call.due = NEVER;
      call.deadline = 0;
      call.reason = content(d.reason ?? "outcome not confirmed");
      await saveCall(c, call);
      await c.event("tool.unknown", publicCall(call), t);
      await advance(c, t);
      break;
    }
    case "succeeded":
    case "failed":
    case "canceled":
      await resolveCall(c, t, call, d.status, d.result ?? null);
      break;
    default:
      check(false, "unknown observation");
  }
  return {
    executionId: call.executionId,
    status: call.status,
    ...(call.outcome && { resultId: call.outcome.resultId }),
  };
}
// A provider owns the accepted external job, never the agent or tool lease.
// Polling, reconciliation and push delivery use the same session lock and result.
async function completeJob(tx: RuntimeTransaction, p: Principal, d: Data) {
  const managed = p.kind === "hands" && p.dispatch === "rocketmq";
  allow(managed || p.kind === "completion");
  const c = await Context.open(tx, p, id(d.sessionId));
  const call = await readCall(c, d.executionId);
  allow(
    (managed
      ? call.binding.route === "hands" && call.completionWorker === p.subject
      : call.binding.completionSubject === p.subject) &&
      call.binding.target === id(p.target, "target") &&
      (p.owner === undefined || p.owner === call.subject),
  );
  check(
    ["succeeded", "failed", "canceled"].includes(d.status),
    "terminal status required",
  );
  const handle = content(d.handle, "handle", 2048);
  conflict(
    managed
      ? handle === call.executionId && (!call.handle || call.handle === handle)
      : call.handle && call.handle === handle,
    "external handle not confirmed",
  );
  return c.once("completion:" + call.executionId, d.receiptId, d, async () => {
    if (call.outcome) {
      conflict(
        call.status === d.status &&
          hash(call.outcome.result) === hash(d.result ?? null),
        "completion disagrees with recorded result",
      );
      return {
        executionId: call.executionId,
        status: call.status,
        resultId: call.outcome.resultId,
      };
    }
    conflict(
      call.status === "running" || call.status === "unknown",
      "job not awaiting completion",
    );
    if (d.status === "succeeded")
      conflict(
        call.stages?.every((s) => s.done) ?? true,
        "unfinished tool stage",
      );
    return observe(c, call, { status: d.status, result: d.result, handle });
  });
}

export async function hands(
  tx: RuntimeTransaction,
  p: Principal,
  op: string,
  d: Data,
  lease: number,
  personal = false,
) {
  if (op === "complete") return completeJob(tx, p, d);
  allow(p.kind === "hands" || p.kind === "connector");
  const target = id(p.target, "target");
  allow(target.startsWith("personal:") === personal);
  if (op === "presence") return presence(tx, p, d);
  if (op === "heartbeat") {
    await tx.exec(
      `INSERT INTO agentrt_devices(tenant,target,subject,expires,payload) VALUES(?,?,?,?,?)
   ON CONFLICT(tenant,target) DO UPDATE SET subject=excluded.subject,expires=excluded.expires,payload=excluded.payload`,
      p.tenant,
      target,
      p.subject,
      tx.now + lease * 2,
      JSON.stringify({
        tools: d.tools ?? [],
        owner: p.owner,
        workspace: d.workspace,
        manifest: d.manifest,
      }),
    );
    return { target, leaseMs: lease };
  }
  if (
    op === "claim" &&
    (await tx.one(
      "SELECT 1 FROM agentrt_drains WHERE tenant=? AND subject=?",
      p.tenant,
      p.subject,
    ))
  )
    return { draining: true };
  if (op === "claim") return next(tx, p, p.kind, target, lease, d);
  const c = await Context.open(tx, p, id(d.sessionId));
  const call = await readCall(c, d.executionId);
  allow(call.binding.route === p.kind && call.binding.target === target);
  if (op === "get") return publicCall(call);
  const verify = () =>
    check(
      call.status === "running" &&
        call.owner === p.subject &&
        call.iteration === d.iteration &&
        call.deadline > tx.now &&
        !call.outcome,
      "execution lease expired",
      "FENCED",
      409,
    );
  if (op === "renew") {
    verify();
    call.deadline = tx.now + lease;
    // The original lease may still be heartbeating while a cancellation is due.
    call.due =
      call.cancel && call.leaseAction !== "cancel" ? tx.now : call.deadline;
    await saveCall(c, call);
    const reply = { cancel: !!call.cancel, deadline: call.deadline };
    if (d.admit !== true) return reply;
    // Lookup and cancellation remain legal after revocation. Starting or
    // repeating an effect requires a fresh execution grant and no known handle.
    const t = await readTurn(c, call.turnId);
    const denied =
      call.cancel ||
      call.handle ||
      c.permit() === "revoked" ||
      (t.expiresAt !== undefined && t.expiresAt <= c.now) ||
      !(await c.canRun(t.subject));
    const deferred =
      c.permit() === "expired" ||
      t.status === "paused" ||
      t.status === "interrupted";
    // An immutable ledger completion can overtake the initial running receipt.
    // Bind it only after successful start admission, independent of query leases.
    if (
      p.kind === "hands" &&
      p.dispatch === "rocketmq" &&
      !denied &&
      !deferred
    ) {
      call.completionWorker = p.subject;
      await saveCall(c, call);
    }
    if (personal && !denied && !deferred && call.deviceAdmitted === false) {
      call.deviceAdmitted = true;
      await saveCall(c, call);
    }
    return {
      ...reply,
      admission: denied ? "denied" : deferred ? "deferred" : "allowed",
    };
  }
  return c.once("observation:" + call.executionId, d.receiptId, d, async () => {
    verify();
    if (personal && call.deviceAdmitted === false)
      allow(d.status === "failed" || d.status === "canceled");
    if (op === "stage") {
      const t = await readTurn(c, call.turnId);
      if (d.action === "begin") {
        allow(
          !call.cancel &&
            t.status !== "paused" &&
            t.status !== "interrupted" &&
            c.permit() === "active" &&
            (await c.canRun(t.subject)),
        );
        conflict(!t.expiresAt || t.expiresAt > c.now, "expired");
      }
      const receipt = await stage(c, call, d);
      await saveCall(c, call);
      if (d.action === "complete" || receipt.action !== "reuse")
        await c.event(
          "tool.stage",
          {
            executionId: call.executionId,
            operationId: receipt.operationId,
            name: d.name,
            index: d.index,
            action: d.action === "complete" ? "complete" : receipt.action,
          },
          t,
        );
      return receipt;
    }
    if (op === "output") {
      conflict(d.offset === (call.offset ?? 0), "output gap");
      const chunk = content(d.chunk, "output", 65536);
      call.offset = (call.offset ?? 0) + Buffer.byteLength(chunk);
      call.output = ((call.output ?? "") + chunk).slice(-32768);
      await saveCall(c, call);
      await c.event(
        "tool.output",
        { ...publicCall(call), chunk },
        await readTurn(c, call.turnId),
      );
      return { offset: call.offset };
    }
    check(op === "observe", "unknown operation");
    if (d.status === "succeeded")
      conflict(
        call.stages?.every((s) => s.done) ?? true,
        "unfinished tool stage",
      );
    return observe(c, call, d);
  });
}
