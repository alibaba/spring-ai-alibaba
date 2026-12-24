import { instances, drainInstance } from "./instances.js";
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
      // Broker acceptance is not a lease. Keep an alarm until a targeted claim
      // replaces it. A late acknowledgement cannot disarm a newer generation.
      if (tx.dispatch) {
        const row = await tx.one(
          "SELECT body FROM agentrt_outbox WHERE tenant=? AND message_id=? AND receipt=?",
          p.tenant,
          id(d.messageId),
          id(d.receipt),
        );
        if (!row) return { removed: false };
        const hint = JSON.parse(row.body);
        const owner = hint.type === "turn-owner";
        if (!owner || hint.expires > tx.now) {
          const base = owner
            ? 500
            : hint.type === "hands-controls"
              ? 1000
              : 2000;
          const backoff = Math.min(
            owner ? 2000 : 30000,
            base * 2 ** Math.min(5, (hint.attempt ?? 1) - 1),
          );
          await tx.exec(
            "UPDATE agentrt_outbox SET receipt=NULL,available=? WHERE tenant=? AND message_id=? AND receipt=?",
            Math.min(hint.expires ?? NEVER, tx.now + backoff),
            p.tenant,
            d.messageId,
            d.receipt,
          );
          return { removed: false };
        }
      }
      const removed = await tx.exec(
        "DELETE FROM agentrt_outbox WHERE tenant=? AND message_id=? AND receipt=?",
        p.tenant,
        id(d.messageId),
        id(d.receipt),
      );
      return { removed: !!removed };
    }
    const items = [];
    const limit = tx.dispatch ? integer(d.limit ?? 16, 1, 128) : 16;
    const due = (priority: number, size: number) =>
      tx.rows(
        "SELECT message_id,body FROM agentrt_outbox WHERE tenant=? AND priority=? AND available<=? ORDER BY available LIMIT ?" +
          (tx.pg ? " FOR UPDATE SKIP LOCKED" : ""),
        p.tenant,
        priority,
        tx.now,
        size,
      );
    // Reserve capacity for ordinary work during a control burst.
    const rows = tx.dispatch
      ? await due(1, Math.max(1, Math.floor(limit * 0.75)))
      : [];
    if (rows.length < limit) rows.push(...(await due(0, limit - rows.length)));
    for (const row of rows) {
      const hint = JSON.parse(row.body);
      if (hint.type === "turn-owner" && hint.expires <= tx.now) {
        await tx.exec(
          "DELETE FROM agentrt_outbox WHERE tenant=? AND message_id=?",
          p.tenant,
          row.message_id,
        );
        continue;
      }
      const receipt = crypto.randomUUID();
      if (tx.dispatch) hint.attempt = (hint.attempt ?? 0) + 1;
      await tx.exec(
        "UPDATE agentrt_outbox SET receipt=?,available=?,body=? WHERE tenant=? AND message_id=?",
        receipt,
        tx.now + (tx.dispatch ? 5000 : 60000),
        JSON.stringify(hint),
        p.tenant,
        row.message_id,
      );
      items.push({ receipt, hint });
    }
    if (!items.length && rows.length) return { items, retryAfter: 1 };
    if (!items.length && tx.dispatch && d.waitMs) {
      const row = await tx.one(
        "SELECT MIN(available) AS due FROM agentrt_outbox WHERE tenant=? AND available>?",
        p.tenant,
        tx.now,
      );
      // Bound the quiet period for deployments without a cross-replica notifier.
      return {
        items,
        retryAfter:
          row?.due == null ? 1000 : Math.min(1000, Number(row.due) - tx.now),
      };
    }
    return { items };
  }
  allow(p.kind === "admin");
  if (op === "workers") return { instances: await instances(tx, p.tenant) };
  if (op === "drain") {
    if (d.instanceId !== undefined) return drainInstance(tx, p, d);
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
    const due = await tx.rows(
      "SELECT priority,COUNT(*) AS count,MIN(available) AS oldest FROM agentrt_outbox WHERE tenant=? AND available<=? GROUP BY priority",
      p.tenant,
      tx.now,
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
      dispatchDue: due.reduce((sum, row) => sum + Number(row.count), 0),
      controlsDue: Number(
        due.find((row) => Number(row.priority) === 1)?.count ?? 0,
      ),
      dispatchLagMs: Math.max(
        0,
        ...due.map((row) => tx.now - Number(row.oldest)),
      ),
      costs,
      retries: Number(retries.count),
      overdue: Number(delayed.count),
      maxDelayMs:
        delayed.earliest === null ? 0 : tx.now - Number(delayed.earliest),
    };
  }
  const c = await Context.open(tx, p, id(d.sessionId));
  if (op === "diagnostics") {
    const t = await readTurn(c, id(d.turnId));
    const page = await c.diagnosticEvents(
      t.turnId,
      integer(d.after ?? 0, 0, NEVER),
    );
    // Claim metadata belongs to the execution journal. Keep worker identities
    // out of public session events, and exclude checkpoints from this query.
    const owners = page.events.length
      ? await tx.rows(
          `SELECT run_id,${tx.pg ? "payload::json->'metadata'->>'instanceId'" : "json_extract(payload,'$.metadata.instanceId')"} AS instance
       FROM agentrt_steps WHERE tenant=? AND sid=? AND turn_id=? AND kind='claim' AND seq>? AND seq<=?`,
          ...c.sk,
          t.turnId,
          d.after ?? 0,
          Number(page.events.at(-1)!.seq),
        )
      : [];
    const tools = await tx.rows(
      "SELECT exec_id AS execution,status,route,worker_instance AS instance FROM agentrt_calls WHERE tenant=? AND sid=? AND turn_id=? ORDER BY exec_id LIMIT 100",
      ...c.sk,
      t.turnId,
    );
    const state = await tx.one(
      "SELECT COUNT(*) AS attempts,COUNT(CASE WHEN ordinal>1 THEN 1 END) AS retries FROM agentrt_attempts WHERE tenant=? AND sid=? AND turn_id=?",
      ...c.sk,
      t.turnId,
    );
    const reason =
      t.reason &&
      [
        "approval",
        "participants",
        "cancel_pending",
        "reconcile",
        "tool",
        "model_worker",
        "signal",
        "retry",
        "execution_grant",
        "authorization_required",
        "ownership_limit",
        "journal_incompatible",
        "program_history_invalid",
        "context_unavailable",
        "program_changed",
        "paused",
      ].includes(t.reason)
        ? t.reason
        : undefined;
    return {
      reason,
      traceId: t.traceparent?.split("-")[1],
      turnId: t.turnId,
      status: t.status,
      phase: t.phase,
      epoch: t.epoch,
      instanceId: t.instanceId,
      createdAt: t.createdAt,
      updatedAt: t.updatedAt,
      due: t.due < NEVER ? t.due : undefined,
      attempts: Number(state.attempts),
      retries: Number(state.retries),
      tokens: t.tokens,
      costMicros: t.modelCostMicros,
      tools,
      ...page,
      events: page.events.map((ev) =>
        ev.type === "turn.claimed"
          ? {
              ...ev,
              instanceId:
                owners.find((o) => o.run_id === ev.runId)?.instance ??
                undefined,
            }
          : ev,
      ),
    };
  }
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
