import { operationViews } from "./operations.js";
import { readTurn, readCall, readCalls } from "./store.js";
import { id, type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { cursor, parseCursor } from "../shared/cursors.js";
import { hash, allow, bound } from "../shared/records.js";
import { publicCall, visible, type Turn, type Call } from "./records.js";

export async function authorizeTool(c: Context, d: Data) {
  const p = c.actor;
  allow(p.platform && c.session.owner === p.subject && c.session.grant);
  const call = await readCall(c, id(d.executionId));
  const turn = await readTurn(c, call.turnId);
  allow(
    call.threadId === d.threadId &&
      call.turnId === d.turnId &&
      call.callId === d.callId &&
      call.name === d.name &&
      call.binding.route === "hands" &&
      call.binding.target === d.target &&
      hash(call.args) === hash(d.args),
  );
  if (
    call.outcome ||
    call.cancel ||
    !call.iteration ||
    call.status !== "running" ||
    c.permit() === "revoked" ||
    !(await c.canRun(turn.subject))
  )
    return { status: "denied" };
  return {
    status:
      c.permit() === "expired" || turn.status === "paused"
        ? "deferred"
        : "allowed",
  };
}

export async function pending(c: Context) {
  const { tx, sk, actor: p } = c;

  allow(p.platform && c.session.owner === p.subject && c.session.grant);
  const activeTurns = (
    await tx.rows(
      "SELECT turn_id FROM agentrt_turns WHERE tenant=? AND sid=? AND active=1 ORDER BY ordinal",
      ...sk,
    )
  ).map((row) => row.turn_id);
  const active = activeTurns.length > 0;
  const callbacks: Data[] = [],
    cancellationChecks: Data[] = [];
  if (active) {
    const runnable = c.permit() === "active";
    for (const row of await tx.rows(
      "SELECT payload FROM agentrt_calls WHERE tenant=? AND sid=? AND route='callback' AND status='pending' ORDER BY exec_id LIMIT 64",
      ...sk,
    )) {
      const call: Call = JSON.parse(row.payload);
      if (runnable) callbacks.push({ ...publicCall(call), args: call.args });
      // A revoked principal must never receive arguments or a callback handle.
      if (call.cancel)
        cancellationChecks.push({
          turnId: call.turnId,
          executionId: call.executionId,
        });
    }
  }
  return {
    active,
    activeTurns,
    callbacks,
    ...(cancellationChecks.length && { cancellationChecks }),
  };
}

export async function usage(c: Context, scope?: string, d: Data = {}) {
  // Only a signed platform request can aggregate its delegated Turn tree.
  const family = !!c.actor.platform && d.includeChildren === true;
  const args: string[] = [...c.sk];
  let filter = "t.tenant=? AND t.sid=?";
  if (family) {
    const root = d.turnId === undefined ? undefined : id(d.turnId, "turnId");
    filter =
      "t.tenant=? AND ((t.sid=?" +
      (root ? " AND t.turn_id=?" : "") +
      ") OR EXISTS (SELECT 1 FROM agentrt_task_members m WHERE m.tenant=t.tenant AND m.sid=t.sid AND m.turn_id=t.turn_id AND m.root_sid=?" +
      (root ? " AND m.root_turn=?" : "") +
      "))";
    if (root) args.push(root);
    args.push(c.sid);
    if (root) args.push(root);
  }
  for (const [key, column] of [
    ["threadId", "t.tid"],
    ["turnId", "t.turn_id"],
    ["runId", "a.run_id"],
  ] as const) {
    if (family && key === "turnId") continue;
    const value = key === "threadId" ? scope : d[key];
    if (value !== undefined) {
      filter += " AND " + column + "=?";
      args.push(id(value, key));
    }
  }
  const rows = await c.tx.rows(
    `SELECT o.kind,COUNT(DISTINCT o.op_id) AS logical,COUNT(a.attempt_id) AS attempts,COUNT(m.attempt_id) AS metered,
 SUM(m.input_tokens) AS inputs,SUM(m.output_tokens) AS outputs,SUM(m.cost_micros) AS cost,COUNT(m.cost_micros) AS priced
 FROM agentrt_turns t JOIN agentrt_operations o ON t.tenant=o.tenant AND t.sid=o.sid AND t.turn_id=o.turn_id
 LEFT JOIN agentrt_attempts a ON o.tenant=a.tenant AND o.sid=a.sid AND o.turn_id=a.turn_id AND o.op_id=a.op_id
 LEFT JOIN agentrt_metering m ON m.tenant=a.tenant AND m.sid=a.sid AND m.attempt_id=a.attempt_id WHERE ` +
      filter +
      " GROUP BY o.kind",
    ...args,
  );
  const total = (kinds: string[], field: string) =>
    rows
      .filter((r) => kinds.includes(r.kind))
      .reduce((n, r) => n + Number(r[field] ?? 0), 0);
  const model = (field: string) => total(["model", "compaction"], field);
  const tools = (field: string) =>
    total(["tool", "delegate", "activity"], field);
  const turns = await c.tx.one(
    "SELECT COUNT(DISTINCT t.turn_id) AS n FROM agentrt_turns t " +
      (d.runId !== undefined
        ? "JOIN agentrt_attempts a ON t.tenant=a.tenant AND t.sid=a.sid AND t.turn_id=a.turn_id "
        : "") +
      "WHERE " +
      filter,
    ...args,
  );
  return {
    turns: Number(turns.n),
    logicalModelCalls: model("logical"),
    modelAttempts: model("attempts"),
    unmeteredAttempts: model("attempts") - model("metered"),
    unpricedAttempts: model("attempts") - model("priced"),
    inputTokens: model("inputs"),
    outputTokens: model("outputs"),
    modelCostMicros: model("priced") ? model("cost") : undefined,
    compactionAttempts: total(["compaction"], "attempts"),
    toolCalls: tools("logical"),
    toolAttempts: tools("attempts"),
    toolCostMicros: tools("priced") ? tools("cost") : undefined,
  };
}
export async function turnView(
  c: Context,
  turnId: string,
  graph: boolean,
  write: boolean,
) {
  const { tx, sk } = c;
  const t = await readTurn(c, turnId);
  const tools = (await readCalls(c, t)).map((x) => ({
    ...publicCall(x),
    output: x.output,
    ...(write ? { result: x.outcome?.result } : {}),
  }));
  const steps = graph
    ? await tx.rows(
        "SELECT run_id,seq,kind FROM agentrt_steps WHERE tenant=? AND sid=? AND turn_id=? ORDER BY seq",
        ...sk,
        t.turnId,
      )
    : undefined;
  return {
    ...visible(t),
    tools,
    steps,
    parent: t.parent,
    modelCalls: t.modelCalls,
    tokens: t.tokens,
    remaining: {
      modelCalls:
        t.maxModelCalls == null
          ? undefined
          : Math.max(0, t.maxModelCalls - t.modelCalls),
      tokens:
        t.maxTokensPerTurn == null
          ? undefined
          : Math.max(
              0,
              t.maxTokensPerTurn -
                (t.tokens?.input ?? 0) -
                (t.tokens?.output ?? 0),
            ),
    },
    operations: graph ? await operationViews(c, t.turnId) : undefined,
  };
}

async function listTurns(c: Context, scope?: string, windowSize?: number) {
  const { tx, sk } = c;
  const filter = scope ? " AND tid=?" : "";
  const args = scope ? [...sk, scope] : sk;
  if (windowSize) {
    const recent = await tx.rows(
      "SELECT ordinal,payload FROM agentrt_turns WHERE tenant=? AND sid=?" +
        filter +
        " ORDER BY ordinal DESC LIMIT ?",
      ...args,
      windowSize,
    );
    recent.reverse();
    const older =
      recent.length === windowSize
        ? await tx.rows(
            "SELECT payload FROM agentrt_turns WHERE tenant=? AND sid=? AND active=1" +
              filter +
              " AND ordinal<? ORDER BY ordinal",
            ...args,
            Number(recent[0].ordinal),
          )
        : [];
    return [...older, ...recent].map((row) => JSON.parse(row.payload) as Turn);
  }
  const turns: Turn[] = (
    await tx.rows(
      "SELECT payload FROM agentrt_turns WHERE tenant=? AND sid=?" +
        filter +
        " ORDER BY ordinal",
      ...args,
    )
  ).map((r) => JSON.parse(r.payload));
  return turns;
}

// Keep the private checkpoint, model inputs and hidden tool arguments inside Execution.
export async function executionView(
  c: Context,
  write: boolean,
  approve: boolean,
  scope?: string,
  includeMessages = false,
  windowSize?: number,
) {
  const { tx, sk } = c;
  const turns = await listTurns(c, scope, windowSize);
  const tools: Data[] = [],
    interactions: Data[] = [];
  // Load tool state for exactly the returned turns, including old outstanding
  // approvals. Chunk IDs to stay within SQLite and PostgreSQL parameter limits.
  const selected = windowSize || scope ? turns.map((t) => t.turnId) : undefined;
  const rows: { payload: string }[] = selected
    ? []
    : await tx.rows(
        "SELECT payload FROM agentrt_calls WHERE tenant=? AND sid=?",
        ...sk,
      );
  if (selected)
    for (let i = 0; i < selected.length; i += 300) {
      const ids = selected.slice(i, i + 300);
      rows.push(
        ...(await tx.rows(
          `SELECT payload FROM agentrt_calls WHERE tenant=? AND sid=? AND turn_id IN (${ids.map(() => "?").join(",")})`,
          ...sk,
          ...ids,
        )),
      );
    }
  for (const row of rows) {
    const x: Call = JSON.parse(row.payload);
    if (scope && x.threadId !== scope) continue;
    tools.push(publicCall(x));
    if (!x.outcome && x.interactionId) {
      const canRespond = x.status === "approval" ? approve : write;
      interactions.push({
        ...publicCall(x),
        canRespond,
        ...(canRespond ? { args: x.args } : {}),
      });
    }
  }

  const pendingInputs =
    includeMessages && write
      ? turns.flatMap((t) =>
          ["queued", "running", "waiting", "paused"].includes(t.status)
            ? t.controls
                .filter((ctrl) => ["steer", "inject"].includes(ctrl.action))
                .map(({ subject, input, requestId, action, sourceTurnId }) => ({
                  turnId: t.turnId,
                  action,
                  ...(sourceTurnId && { sourceTurnId }),
                  subject,
                  input,
                  requestId,
                }))
            : [],
        )
      : undefined;
  return {
    turns: turns.map(visible),
    tools,
    interactions,
    ...(pendingInputs?.length ? { pendingInputs } : {}),
  };
}

export async function runs(c: Context, d: Data, scope?: string) {
  const limit = bound(d.limit, 100, 500);
  const status = d.status == null ? null : id(d.status);
  const filter = hash([scope ?? null, status]);
  const after = d.cursor
    ? parseCursor(d.cursor, c.tenant, c.sid, filter, "runs")
    : 0;
  const rows = await c.tx.rows(
    "SELECT ordinal,payload FROM agentrt_turns WHERE tenant=? AND sid=? AND ordinal>?" +
      (scope ? " AND tid=?" : "") +
      (status ? " AND status=?" : "") +
      " ORDER BY ordinal LIMIT ?",
    ...c.sk,
    after,
    ...(scope ? [scope] : []),
    ...(status ? [status] : []),
    limit + 1,
  );
  const more = rows.length > limit;
  return {
    items: rows.slice(0, limit).map((row) => visible(JSON.parse(row.payload))),
    hasMore: more,
    cursor: more
      ? cursor(c.tenant, c.sid, Number(rows[limit - 1].ordinal), filter, "runs")
      : undefined,
  };
}

export async function jobs(c: Context, d: Data) {
  const args: any[] = [...c.sk];
  let filter = "";
  if (d.parentId !== undefined) {
    filter += " AND j.parent_id=?";
    args.push(id(d.parentId));
  }
  if (d.jobId !== undefined) {
    filter += " AND t.turn_id=?";
    args.push(id(d.jobId));
  }
  const limit = bound(d.limit, 100, 500);
  const scope = hash([d.parentId ?? null, d.jobId ?? null, "jobs"]);
  const after = d.cursor
    ? parseCursor(d.cursor, c.tenant, c.sid, scope, "runs")
    : 0;
  const rows = await c.tx.rows(
    `SELECT t.ordinal,t.payload,j.exec_id,j.mode,j.parent_id FROM agentrt_jobs j JOIN agentrt_turns t ON t.tenant=j.tenant AND t.sid=j.sid AND t.turn_id=j.turn_id
 WHERE j.tenant=? AND j.sid=?` +
      filter +
      " AND t.ordinal>? ORDER BY t.ordinal LIMIT ?",
    ...args,
    after,
    limit + 1,
  );
  return {
    items: rows.slice(0, limit).map((row) => {
      const t: Turn = JSON.parse(row.payload);
      return {
        ...visible(t),
        jobId: t.turnId,
        parentId: row.parent_id,
        executionId: row.exec_id,
        mode: row.mode,
        waitingOn: t.pending,
      };
    }),
    cursor:
      rows.length > limit
        ? cursor(
            c.tenant,
            c.sid,
            Number(rows[limit - 1].ordinal),
            scope,
            "runs",
          )
        : undefined,
  };
}
