import { check, id, type Data } from "@agentrt/protocol";
import type { Context } from "../shared/context.js";
import { hash, NEVER, uuid } from "../shared/records.js";
import type { Turn } from "./records.js";

// One replaceable alarm per object, written with its lease. A new claim
// moves the alarm to lease expiry; old broker receipts cannot remove it.
type Kind = "turn-ready" | "hands-commands" | "hands-controls" | "turn-owner";
function key(c: Context, kind: Kind, target: string) {
  return hash([c.sid, kind.startsWith("hands-") ? "hands" : kind, target]);
}
export async function schedule(
  c: Context,
  kind: Kind,
  target: string,
  due: number,
  fields: Data,
) {
  const messageId = key(c, kind, target);
  if (due >= NEVER) {
    await c.tx.exec(
      "DELETE FROM agentrt_outbox WHERE tenant=? AND message_id=?",
      c.tenant,
      messageId,
    );
    return;
  }
  // Some reschedules (for example a still-running tool) do not emit a
  // session event. Wake Dispatch so it can arm the earlier deadline.
  if (due < c.now + 1000)
    c.tx.changedSession = { tenant: c.tenant, sid: c.sid };
  const body = {
    messageId,
    dispatchId: uuid(),
    sessionId: c.sid,
    type: kind,
    scheduledAt: due,
    ...fields,
  };
  await c.tx.exec(
    `INSERT INTO agentrt_outbox(tenant,sid,message_id,available,body,priority)
    VALUES(?,?,?,?,?,?) ON CONFLICT(tenant,message_id) DO UPDATE SET
    available=excluded.available,body=excluded.body,priority=excluded.priority,receipt=NULL`,
    ...c.sk,
    messageId,
    due,
    JSON.stringify(body),
    kind === "turn-owner" || kind === "hands-controls" ? 1 : 0,
  );
}
export async function signalOwner(c: Context, t: Turn, action: string) {
  if (c.tx.dispatch && t.instanceId && t.runId && t.worker)
    await schedule(c, "turn-owner", t.runId, c.now, {
      action,
      traceparent: t.traceparent,
      worker: t.worker,
      expires: t.deadline,
      instanceId: t.instanceId,
      turnId: t.turnId,
      runId: t.runId,
      epoch: t.epoch,
    });
}
// Recheck under the session lock. A duplicate cannot take a subsequent lease.
export async function currentDispatch(
  c: Context,
  kind: Kind,
  target: string,
  d: Data,
) {
  if (d.dispatchId === undefined) return true;
  const row = await c.tx.one(
    "SELECT body FROM agentrt_outbox WHERE tenant=? AND message_id=?",
    c.tenant,
    key(c, kind, target),
  );
  if (!row) return false;
  const hint = JSON.parse(row.body);
  return hint.dispatchId === id(d.dispatchId) && hint.type === kind;
}
export function directed(d: Data, required: boolean, object: string) {
  if (d.dispatchId === undefined) {
    check(!required, "MQ dispatch required");
    return false;
  }
  id(d.sessionId);
  id(d[object]);
  id(d.dispatchId);
  check(!d.waitMs, "directed claim cannot wait");
  return true;
}

// A signal is a hint to recheck the durable control state. Only a matching
// process can acknowledge the latest generation. A late ACK cannot clear a
// newer pause or cancellation, even for the same run.
export async function confirmSignal(c: Context, t: Turn, d: Data) {
  const messageId = key(c, "turn-owner", id(d.runId));
  const row = await c.tx.one(
    "SELECT body FROM agentrt_outbox WHERE tenant=? AND sid=? AND message_id=?" +
      (c.tx.pg ? " FOR UPDATE" : ""),
    ...c.sk,
    messageId,
  );
  if (!row) return { received: false };
  const hint = JSON.parse(row.body);
  if (
    hint.dispatchId !== id(d.dispatchId) ||
    hint.turnId !== t.turnId ||
    hint.epoch !== d.epoch ||
    hint.instanceId !== id(d.instanceId) ||
    hint.worker !== c.actor.subject
  )
    return { received: false };
  await c.tx.exec(
    "DELETE FROM agentrt_outbox WHERE tenant=? AND sid=? AND message_id=?",
    ...c.sk,
    messageId,
  );
  if (hint.expires <= c.now) return { received: false };
  await c.event(
    "turn.control_received",
    {
      action: hint.action,
      deliveryMs: Math.max(0, c.now - hint.scheduledAt),
      dispatchId: hint.dispatchId,
      runId: hint.runId,
    },
    t,
  );
  return { received: true };
}
