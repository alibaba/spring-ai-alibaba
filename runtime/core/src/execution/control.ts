import { signalOwner } from "./dispatch.js";
import { timerOnly } from "./program.js";
import { check, id, content, type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { NEVER, allow, conflict } from "../shared/records.js";
import { terminal, publicCall, type Turn } from "./records.js";
import { saveTurn, saveCall, readTurn, readCalls } from "./store.js";
import { finish, launch, resolveCall, advance, release } from "./turn.js";

export async function cancel(c: Context, t: Turn) {
  if (terminal(t) || t.status === "canceling") return;
  await signalOwner(c, t, "cancel");
  t.status = "canceling";
  release(t);
  t.due = NEVER;
  await saveTurn(c, t);
  await c.event("turn.cancel_requested", {}, t);
  const children: string[] = [...(t.participants ?? [])];
  let verifyAfter = 0;
  for (const call of await readCalls(c, t)) {
    if (call.outcome) {
      if (
        call.binding.route === "delegate" &&
        call.handle &&
        call.delegateMode !== "detached"
      )
        children.push(call.handle);
      continue;
    }
    if (
      call.status === "approval" ||
      (call.status === "pending" && call.binding.route !== "callback")
    ) {
      await resolveCall(c, t, call, "canceled", null, false);
      continue;
    }
    if (
      call.binding.target?.startsWith("personal:") &&
      call.status === "running"
    ) {
      if (call.deviceAdmitted === false || call.name === "read_file") {
        await resolveCall(c, t, call, "canceled", null, false);
        continue;
      }
      // A permanently revoked device cannot acknowledge cancellation. Let
      // the original owner return a receipt until its lease has elapsed.
      verifyAfter = Math.max(verifyAfter, call.deadline, c.now);
    }
    call.cancel = true;
    if (call.binding.route === "local") {
      call.status = "unknown";
      delete call.retryAt;
      call.reason = "canceled during local execution";
      await c.event("tool.unknown", publicCall(call), t);
    }
    if (
      call.binding.route === "delegate" &&
      call.handle &&
      call.delegateMode !== "detached"
    )
      children.push(call.handle);
    if (
      ["connector", "hands"].includes(call.binding.route) &&
      call.status !== "unknown"
    )
      call.due = c.now;
    await saveCall(c, call);
  }
  if (verifyAfter)
    await c.tx.exec(
      "INSERT INTO agentrt_deadlines(tenant,sid,turn_id,due) VALUES(?,?,?,?) ON CONFLICT(tenant,sid,turn_id) DO UPDATE SET due=excluded.due",
      ...c.sk,
      t.turnId,
      verifyAfter,
    );
  await advance(c, t);
  for (const child of children) await cancel(c, await readTurn(c, child));
}
export async function control(c: Context, t: Turn, d: Data) {
  conflict(!terminal(t), "turn finished");
  const action = id(d.action, "action");
  if (d.expectedRevision !== undefined)
    conflict(t.revision === d.expectedRevision, "turn revision changed");
  const op = { requestId: d.requestId, subject: c.actor.subject, action };
  let status = "applied";
  switch (action) {
    case "edit":
    case "withdraw": {
      conflict(
        t.status === "queued" &&
          t.epoch === 0 &&
          !t.parent &&
          !t.participantOf &&
          !t.participants?.length &&
          t.inputRevision === d.expectedInputRevision,
        "queued input changed",
      );
      conflict(t.subject === c.actor.subject, "author required");
      t.inputRevision++;
      if (action === "edit") {
        t.input = content(d.input);
        await saveTurn(c, t);
      } else await finish(c, t, "canceled");
      await c.event(
        "message." + action,
        {
          sequence: t.ordinal,
          messageId: t.messageId,
          inputRevision: t.inputRevision,
          input: action === "edit" ? t.input : undefined,
        },
        t,
      );
      break;
    }
    case "inject":
    case "steer": {
      conflict(
        t.status !== "canceling" && t.phase !== "final",
        "not accepting input",
      );
      let input = d.input;
      if (d.sourceTurnId !== undefined) {
        check(input === undefined, "choose input or queued Turn");
        const source = await readTurn(c, id(d.sourceTurnId));
        // The author must still own the exact queued revision selected for injection.
        conflict(
          d.expectedInputRevision === source.inputRevision &&
            source.status === "queued" &&
            source.epoch === 0 &&
            source.threadId === t.threadId &&
            source.ordinal > t.ordinal &&
            source.subject === c.actor.subject &&
            !source.parent &&
            source.controls.length === 0 &&
            source.signals.length === 0 &&
            t.epoch > 0,
          "source must be an untouched queued Turn behind the active Turn",
        );
        input = source.input;
        await finish(c, source, "canceled");
      }
      await signalOwner(c, t, action);
      t.controls.push({
        ...op,
        input: content(input),
        sourceTurnId: d.sourceTurnId,
      });
      await saveTurn(c, t);
      status = "accepted";
      break;
    }
    case "pause": {
      conflict(t.status !== "canceling" && t.status !== "paused");
      await signalOwner(c, t, action);
      t.status = "paused";
      t.due = NEVER;
      t.reason = "paused";
      release(t);
      await saveTurn(c, t);
      break;
    }
    case "resume": {
      conflict(t.status === "paused" || t.status === "interrupted");
      if (t.deferred) {
        const final = t.deferred;
        delete t.deferred;
        await finish(c, t, final.status, final.output);
        break;
      }
      t.status = "queued";
      t.due = c.now;
      delete t.reason;
      if (
        t.phase === "signal" &&
        (timerOnly(t) || !t.signals.some((x) => x.key === t.waitKey))
      ) {
        t.status = "waiting";
        t.due = t.wakeAt ?? NEVER;
        t.reason = "signal";
      }
      if (t.phase === "tools") await advance(c, t);
      else await saveTurn(c, t);
      break;
    }
    case "withdrawSignal": {
      const rid = id(d.signalId);
      const index = t.signals.findIndex(
        (x) => x.requestId === rid && x.subject === c.actor.subject,
      );
      conflict(index >= 0, "signal missing or already consumed");
      const [removed] = t.signals.splice(index, 1);
      if (
        t.status === "queued" &&
        t.phase === "signal" &&
        removed.key === t.waitKey &&
        !t.signals.some((x) => x.key === t.waitKey)
      ) {
        t.status = "waiting";
        t.reason = "signal";
        t.due = t.wakeAt ?? NEVER;
      }
      await saveTurn(c, t);
      break;
    }
    case "signal": {
      conflict(t.status !== "canceling");
      t.signals.push({
        ...op,
        receivedAt: c.now,
        key: id(d.key),
        value: d.value ?? null,
      });
      if (
        t.phase === "signal" &&
        !timerOnly(t) &&
        t.waitKey === d.key &&
        t.status !== "paused"
      ) {
        t.due = c.now;
        t.status = "queued";
        delete t.reason;
      }
      await saveTurn(c, t);
      break;
    }
    case "confirmChildCancellation": {
      // A signed platform can close a canceled callback only with evidence
      // already recorded by this Runtime. Never start, cancel or read a child
      // execution on the caller's behalf in this path.
      allow(
        c.actor.platform &&
          c.actor.subject === c.session.owner &&
          c.session.grant,
      );
      const child = id(d.childSessionId);
      const executionId = id(d.executionId);
      const call = (await readCalls(c, t)).find(
        (x) => x.executionId === executionId,
      );
      conflict(
        child !== c.sid &&
          t.status === "canceling" &&
          call?.cancel &&
          !call.outcome &&
          call.status === "pending" &&
          call.binding.route === "callback" &&
          d.result === undefined &&
          d.failed === undefined,
        "not a pending child cancellation",
      );
      const receipt = await c.tx.one(
        "SELECT response FROM agentrt_receipts WHERE tenant=? AND sid=? AND scope='request:main' AND rid=? AND subject=?",
        c.tenant,
        child,
        executionId,
        c.session.owner,
      );
      const admitted = receipt ? JSON.parse(receipt.response) : undefined;
      conflict(
        admitted?.status === "accepted" &&
          admitted.requestId === executionId &&
          ["started", "queued"].includes(admitted.disposition) &&
          (await c.tx.one(
            "SELECT 1 FROM agentrt_turns WHERE tenant=? AND sid=? AND tid='main' AND turn_id=? AND status='canceled'",
            c.tenant,
            child,
            admitted.turnId,
          )),
        "child cancellation not confirmed",
      );
      await resolveCall(c, t, call, "canceled", null);
      break;
    }
    case "approve":
    case "respond": {
      allow(c.permit() === "active");
      const call = (await readCalls(c, t)).find(
        (x) => x.interactionId === id(d.interactionId, "interactionId"),
      );
      conflict(call && !call.outcome, "interaction is no longer pending");
      if (action === "approve") {
        conflict(
          call.status === "approval" &&
            typeof d.approved === "boolean" &&
            t.status !== "canceling",
          "approval changed",
        );
        await c.event(
          "approval.resolved",
          {
            ...op,
            interactionId: call.interactionId,
            executionId: call.executionId,
            approved: d.approved,
          },
          t,
        );
        delete call.interactionId;
        if (d.approved) {
          await launch(c, t, call);
          await advance(c, t);
        } else {
          call.denied = true;
          await resolveCall(c, t, call, "failed", { error: "denied" });
        }
      } else {
        conflict(
          call.status === "pending" && call.binding.route === "callback",
        );
        await resolveCall(
          c,
          t,
          call,
          d.failed ? "failed" : "succeeded",
          d.result ?? null,
        );
      }
      break;
    }
    case "cancel":
      await cancel(c, t);
      if (t.status === "canceling") status = "accepted";
      break;
    default:
      check(false, "unsupported control");
  }
  const receipt = { ...op, turnId: t.turnId, status };
  await c.event("control." + status, receipt, t);
  return receipt;
}
