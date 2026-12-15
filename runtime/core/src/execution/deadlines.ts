import { readTurn } from "./store.js";
import { Context, type RuntimeTransaction } from "../shared/context.js";

import { terminal } from "./records.js";
import { cancel } from "./control.js";

export async function expireNext(tx: RuntimeTransaction) {
  const row = await tx.one(
    `SELECT d.tenant,d.sid,d.turn_id FROM saa_deadlines d JOIN saa_sessions s ON s.tenant=d.tenant AND s.sid=d.sid
         WHERE d.due<=? ORDER BY d.due LIMIT 1` +
      (tx.pg ? " FOR UPDATE OF s SKIP LOCKED" : ""),
    tx.now,
  );
  if (!row) return;
  const c = await Context.open(
    tx,
    { tenant: row.tenant, subject: "timer", kind: "admin" },
    row.sid,
  );
  const t = await readTurn(c, row.turn_id);
  await tx.exec(
    "DELETE FROM saa_deadlines WHERE tenant=? AND sid=? AND turn_id=?",
    ...c.sk,
    t.turnId,
  );
  if (!terminal(t) && t.status !== "canceling") {
    await c.event("turn.expired", { expiresAt: t.expiresAt }, t);
    await cancel(c, t);
  }
  return row;
}
