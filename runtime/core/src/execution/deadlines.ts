import { readCalls, readTurn } from "./store.js";
import { Context, type RuntimeTransaction } from "../shared/context.js";

import { advance, uncertainLocal } from "./turn.js";
import { terminal } from "./records.js";
import { cancel } from "./control.js";

export async function expireNext(tx: RuntimeTransaction) {
  const row = await tx.one(
    `SELECT d.tenant,d.sid,d.turn_id FROM agentrt_deadlines d JOIN agentrt_sessions s ON s.tenant=d.tenant AND s.sid=d.sid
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
    "DELETE FROM agentrt_deadlines WHERE tenant=? AND sid=? AND turn_id=?",
    ...c.sk,
    t.turnId,
  );
  if (t.status === "canceling") {
    for (const call of await readCalls(c, t)) {
      if (
        call.cancel &&
        call.status === "running" &&
        call.binding.target?.startsWith("personal:")
      ) {
        delete call.owner;
        await uncertainLocal(
          c,
          t,
          call,
          "Canceled device write needs verification",
        );
      }
    }
    await advance(c, t);
  } else if (!terminal(t)) {
    await c.event("turn.expired", { expiresAt: t.expiresAt }, t);
    await cancel(c, t);
  }
  return row;
}
