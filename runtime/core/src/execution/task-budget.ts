import { id, integer, obj, type Data } from "@agentrt/protocol";
import type { Context } from "../shared/context.js";
import { allow, conflict } from "../shared/records.js";
import type { Turn } from "./records.js";

// Platform-owned child sessions have separate leases. Their shared counter is
// updated in the same transaction as each prepared or recovered model attempt.
export async function taskBudget(c: Context, d: Data) {
  if (d.taskBudget === undefined) return;
  allow(
    c.actor.platform &&
      c.actor.subject === c.session.owner &&
      c.session.grant &&
      d.turnId,
  );
  const raw = obj(d.taskBudget);
  const rootSessionId = id(raw.rootSessionId);
  const rootTurnId = id(raw.rootTurnId);
  const keys = [c.tenant, rootSessionId, rootTurnId, c.session.owner] as const;
  let maxParallel: number;
  if (c.sid === rootSessionId) {
    allow(rootTurnId === d.turnId);
    maxParallel = integer(raw.maxParallel, 1, 64);
    await c.tx.exec(
      "INSERT INTO agentrt_task_budgets(tenant,sid,turn_id,owner,max_calls,used,parallelism,deadline) VALUES(?,?,?,?,?,0,?,?)",
      ...keys,
      integer(raw.maxModelCalls, 1, 1000),
      maxParallel,
      integer(raw.deadline, c.now + 1, Number.MAX_SAFE_INTEGER),
    );
  } else {
    // Serialize competing admissions on the root row, including branch retries.
    const root = await c.tx.one(
      "SELECT parallelism,deadline FROM agentrt_task_budgets WHERE tenant=? AND sid=? AND turn_id=? AND owner=?" +
        (c.tx.pg ? " FOR UPDATE" : ""),
      ...keys,
    );
    allow(root);
    conflict(Number(root.deadline) > c.now, "Task deadline passed");
    maxParallel = Number(root.parallelism);
    const active = await c.tx.one(
      `SELECT COUNT(*) AS n FROM agentrt_task_members m JOIN agentrt_turns t USING(tenant,sid,turn_id)
       WHERE m.tenant=? AND m.root_sid=? AND m.root_turn=? AND t.active=1`,
      c.tenant,
      rootSessionId,
      rootTurnId,
    );
    conflict(Number(active?.n) < maxParallel, "Task parallelism reached");
    await c.tx.exec(
      "INSERT INTO agentrt_task_members(tenant,sid,turn_id,root_sid,root_turn) VALUES(?,?,?,?,?)",
      ...c.sk,
      d.turnId,
      rootSessionId,
      rootTurnId,
    );
  }
  return { rootSessionId, rootTurnId, maxParallel };
}

export async function reserveAttempt(c: Context, t: Turn) {
  if (!t.taskBudget) return true;
  const { rootSessionId, rootTurnId } = t.taskBudget;
  return (
    (await c.tx.exec(
      `UPDATE agentrt_task_budgets SET used=used+1 WHERE tenant=? AND sid=? AND turn_id=?
     AND owner=? AND used<max_calls AND deadline>?`,
      c.tenant,
      rootSessionId,
      rootTurnId,
      c.session.owner,
      c.now,
    )) === 1
  );
}
