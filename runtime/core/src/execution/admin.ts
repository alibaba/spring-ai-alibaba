import { readTurn, readCall } from "./store.js";
import {
  check,
  integer,
  id,
  content,
  type Data,
  type Principal,
} from "@agentrt/protocol";
import { Context, type RuntimeTransaction } from "../shared/context.js";
import { NEVER, conflict, allow } from "../shared/records.js";
import { recover } from "./journal.js";
import { observe } from "./hands.js";

export async function admin(
  tx: RuntimeTransaction,
  p: Principal,
  op: string,
  d: Data,
) {
  if (op === "wake") {
    allow(p.kind === "relay");
    id(d.messageId);
    const generation = integer(d.generation, 1, NEVER);
    const applied = await tx.exec(
      `INSERT INTO agentrt_wakeups(tenant,sid,turn_id,generation)
    SELECT tenant,sid,turn_id,? FROM agentrt_turns WHERE tenant=? AND sid=? AND turn_id=? AND active=1
    ON CONFLICT(tenant,sid,turn_id) DO UPDATE SET generation=excluded.generation WHERE agentrt_wakeups.generation<excluded.generation`,
      generation,
      p.tenant,
      id(d.sessionId),
      id(d.turnId),
    );
    return { accepted: !!applied };
  }
  if (op === "poll" || op === "ack") {
    allow(p.kind === "relay");
    if (op === "ack") {
      const removed = await tx.exec(
        "DELETE FROM agentrt_outbox WHERE tenant=? AND message_id=? AND receipt=?",
        p.tenant,
        id(d.messageId),
        id(d.receipt),
      );
      return { removed: !!removed };
    }
    const items = [];
    for (const row of await tx.rows(
      "SELECT message_id,body FROM agentrt_outbox WHERE tenant=? AND available<=? ORDER BY available LIMIT 16" +
        (tx.pg ? " FOR UPDATE SKIP LOCKED" : ""),
      p.tenant,
      tx.now,
    )) {
      const receipt = crypto.randomUUID();
      await tx.exec(
        "UPDATE agentrt_outbox SET receipt=?,available=? WHERE tenant=? AND message_id=?",
        receipt,
        tx.now + 60000,
        p.tenant,
        row.message_id,
      );
      items.push({ receipt, hint: JSON.parse(row.body) });
    }
    return { items };
  }
  allow(p.kind === "admin");
  if (op === "drain") {
    const subject = id(d.subject);
    check(typeof d.enabled === "boolean", "enabled required");
    if (d.enabled)
      await tx.exec(
        "INSERT INTO agentrt_drains(tenant,subject) VALUES(?,?) ON CONFLICT DO NOTHING",
        p.tenant,
        subject,
      );
    else
      await tx.exec(
        "DELETE FROM agentrt_drains WHERE tenant=? AND subject=?",
        p.tenant,
        subject,
      );
    return { subject, draining: d.enabled };
  }
  if (op === "health") return { time: tx.now };
  if (op === "access") {
    const subject = id(d.subject);
    check(typeof d.enabled === "boolean", "enabled required");
    const version = integer(d.revision, 1, NEVER);
    const changed = await tx.exec(
      `INSERT INTO agentrt_restrictions(tenant,subject,disabled,revision) VALUES(?,?,?,?)
      ON CONFLICT(tenant,subject) DO UPDATE SET disabled=excluded.disabled,revision=excluded.revision
      WHERE agentrt_restrictions.revision<excluded.revision`,
      p.tenant,
      subject,
      d.enabled ? 0 : 1,
      version,
    );
    return { changed: !!changed };
  }
  if (op === "overview") {
    const turns = await tx.rows(
      "SELECT status,harness,COUNT(*) AS count,MIN(due) AS earliest FROM agentrt_turns WHERE tenant=? GROUP BY status,harness",
      p.tenant,
    );
    const tools = await tx.rows(
      "SELECT status,route,COUNT(*) AS count FROM agentrt_calls WHERE tenant=? GROUP BY status,route",
      p.tenant,
    );
    const unresolved = await tx.rows(
      "SELECT sid,turn_id,exec_id,route FROM agentrt_calls WHERE tenant=? AND status='unknown' LIMIT 100",
      p.tenant,
    );
    const devices = await tx.rows(
      "SELECT target,expires FROM agentrt_devices WHERE tenant=?",
      p.tenant,
    );
    const drains = await tx.rows(
      "SELECT subject FROM agentrt_drains WHERE tenant=?",
      p.tenant,
    );
    const pending = await tx.one(
      "SELECT COUNT(*) AS count,MIN(available) AS oldest FROM agentrt_outbox WHERE tenant=?",
      p.tenant,
    );
    const costs = await tx.one(
      "SELECT COUNT(*) AS metered,SUM(input_tokens+output_tokens) AS tokens,SUM(cost_micros) AS cost FROM agentrt_metering WHERE tenant=?",
      p.tenant,
    );
    const delayed = await tx.one(
      "SELECT COUNT(*) AS count,MIN(due) AS earliest FROM agentrt_turns WHERE tenant=? AND active=1 AND due<?",
      p.tenant,
      tx.now,
    );
    const retries = await tx.one(
      "SELECT COUNT(*) AS count FROM agentrt_attempts WHERE tenant=? AND ordinal>1",
      p.tenant,
    );
    return {
      time: tx.now,
      turns,
      tools,
      unresolved,
      devices,
      drains,
      pending,
      costs,
      retries: Number(retries.count),
      overdue: Number(delayed.count),
      maxDelayMs:
        delayed.earliest === null ? 0 : tx.now - Number(delayed.earliest),
    };
  }
  const c = await Context.open(tx, p, id(d.sessionId));
  if (op === "compact") {
    const turn = await readTurn(c, id(d.turnId));
    if (!turn.journal) return { removed: 0 };
    const thread = await c.thread(turn.threadId);
    conflict(
      await recover(c, turn, structuredClone(thread)),
      "checkpoint verification failed",
    );
    const removed = await tx.exec(
      "DELETE FROM agentrt_steps WHERE tenant=? AND sid=? AND turn_id=? AND seq<?",
      ...c.sk,
      turn.turnId,
      turn.journal.base,
    );
    return { removed, retainedFrom: turn.journal.base };
  }
  if (op === "inspect")
    return {
      steps: (
        await tx.rows(
          "SELECT * FROM agentrt_steps WHERE tenant=? AND sid=? AND turn_id=? ORDER BY seq",
          ...c.sk,
          id(d.turnId),
        )
      ).map((row) => ({ ...row, payload: JSON.parse(row.payload) })),
    };
  check(op === "reconcile", "unknown operation");
  return c.once("reconcile", d.requestId, d, async () => {
    const call = await readCall(c, d.executionId);
    conflict(call.status === "unknown", "not awaiting verification");
    check(
      ["succeeded", "failed", "canceled"].includes(d.status),
      "terminal status required",
    );
    await c.event(
      "tool.reconciled",
      {
        executionId: call.executionId,
        operator: p.subject,
        evidence: content(d.evidence),
      },
      await readTurn(c, call.turnId),
    );
    return observe(c, call, d);
  });
}
