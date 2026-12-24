import { schedule } from "./dispatch.js";
import { syncCall } from "./operations.js";
import { id } from "@agentrt/protocol";
import { found, NEVER } from "../shared/records.js";
import { Context } from "../shared/context.js";
import { conflict, type Thread } from "../shared/records.js";
import { terminal, type Turn, type Call } from "./records.js";

export async function saveTurn(ctx: Context, t: Turn, create?: Thread) {
  t.updatedAt = ctx.now;
  const attrs: [string, number, number, string] = [
    t.status,
    terminal(t) ? 0 : 1,
    t.due,
    JSON.stringify(t),
  ];
  const role =
    t.modelWorker && t.phase === "model"
      ? t.placement?.harnessDevice
        ? "device:" + t.placement.harnessDevice
        : "model"
      : "agent";
  if (create) {
    await ctx.tx.exec(
      "INSERT INTO agentrt_turn_routes(tenant,sid,turn_id,queue_name,definition_version,worker_role,agent_id) VALUES(?,?,?,?,?,?,?)",
      ...ctx.sk,
      t.turnId,
      create.definition.queue ?? "default",
      create.definition.version,
      role,
      create.definition.id,
    );
    for (const name of new Set(create.definition.requiredCapabilities ?? [])) {
      await ctx.tx.exec(
        "INSERT INTO agentrt_requirements(tenant,sid,turn_id,capability) VALUES(?,?,?,?)",
        ...ctx.sk,
        t.turnId,
        name,
      );
    }
    await ctx.tx.exec(
      "INSERT INTO agentrt_turns(tenant,sid,tid,turn_id,ordinal,harness,version,model_route,status,active,due,payload) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
      ...ctx.sk,
      t.threadId,
      t.turnId,
      t.ordinal,
      create.definition.harness,
      create.definition.stateVersion,
      create.definition.modelRoute ?? "",
      ...attrs,
    );
  } else {
    if (t.modelWorker)
      await ctx.tx.exec(
        "UPDATE agentrt_turn_routes SET worker_role=? WHERE tenant=? AND sid=? AND turn_id=?",
        role,
        ...ctx.sk,
        t.turnId,
      );
    await ctx.tx.exec(
      "UPDATE agentrt_turns SET status=?,active=?,due=?,payload=?,worker_instance=? WHERE tenant=? AND sid=? AND turn_id=?",
      ...attrs,
      t.status === "running" ? (t.instanceId ?? null) : null,
      ...ctx.sk,
      t.turnId,
    );
  }
  if (ctx.tx.dispatch) {
    const harness =
      create?.definition.harness ??
      (await ctx.thread(t.threadId)).definition.harness;
    if (harness === ctx.tx.dispatch.harness) {
      // Only the thread head can be leased. Promote its successor transactionally.
      const head = await ctx.tx.one(
        `SELECT t.turn_id,t.due,r.worker_role FROM agentrt_turns t
        JOIN agentrt_turn_routes r USING(tenant,sid,turn_id)
        WHERE t.tenant=? AND t.sid=? AND t.tid=? AND t.active=1 ORDER BY t.ordinal LIMIT 1`,
        ...ctx.sk,
        t.threadId,
      );
      if (terminal(t)) await schedule(ctx, "turn-ready", t.turnId, NEVER, {});
      if (head && (terminal(t) || head.turn_id === t.turnId))
        await schedule(
          ctx,
          "turn-ready",
          head.turn_id,
          head.worker_role === "agent" ? Number(head.due) : NEVER,
          {
            turnId: head.turn_id,
            harness,
            threadId: t.threadId,
            traceparent:
              head.turn_id === t.turnId
                ? t.traceparent
                : (await readTurn(ctx, head.turn_id)).traceparent,
          },
        );
    }
  }
}
export async function saveCall(ctx: Context, c: Call, create = false) {
  await syncCall(ctx, c, create);
  const raw = JSON.stringify(c);
  if (create)
    conflict(
      await ctx.tx.exec(
        "INSERT INTO agentrt_calls(tenant,sid,turn_id,exec_id,call_id,route,target,status,due,payload) VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING",
        ...ctx.sk,
        c.turnId,
        c.executionId,
        // The unique index is scoped to a Turn. Model IDs are scoped to
        // a single decision. The original wire ID stays in the payload.
        JSON.stringify([c.stepId, c.callId]),
        c.binding.route,
        c.binding.target ?? "",
        c.status,
        c.due,
        raw,
      ),
      "tool identity reused",
    );
  else
    await ctx.tx.exec(
      "UPDATE agentrt_calls SET status=?,due=?,payload=?,worker_instance=? WHERE tenant=? AND sid=? AND exec_id=?",
      c.status,
      c.due,
      raw,
      c.status === "running" && c.owner ? (c.instanceId ?? null) : null,
      ...ctx.sk,
      c.executionId,
    );
  if (
    ctx.tx.dispatch &&
    c.binding.route === "hands" &&
    c.binding.target === ctx.tx.dispatch.target
  )
    await schedule(
      ctx,
      c.cancel ? "hands-controls" : "hands-commands",
      c.executionId,
      c.outcome ? NEVER : c.due,
      {
        traceparent: c.traceparent,
        executionId: c.executionId,
        target: c.binding.target,
        turnId: c.turnId,
      },
    );
}

export async function readTurn(ctx: Context, turnId: string): Promise<Turn> {
  return JSON.parse(
    found(
      await ctx.tx.one(
        "SELECT payload FROM agentrt_turns WHERE tenant=? AND sid=? AND turn_id=?",
        ...ctx.sk,
        id(turnId, "turnId"),
      ),
    ).payload,
  );
}
export async function readCalls(ctx: Context, t: Turn): Promise<Call[]> {
  const rows = await ctx.tx.rows(
    "SELECT payload FROM agentrt_calls WHERE tenant=? AND sid=? AND turn_id=?",
    ...ctx.sk,
    t.turnId,
  );
  return rows
    .map((row) => JSON.parse(row.payload) as Call)
    .sort((a, b) => a.ordinal - b.ordinal);
}
export async function readCall(
  ctx: Context,
  executionId: string,
): Promise<Call> {
  return JSON.parse(
    found(
      await ctx.tx.one(
        "SELECT payload FROM agentrt_calls WHERE tenant=? AND sid=? AND exec_id=?",
        ...ctx.sk,
        id(executionId),
      ),
    ).payload,
  );
}
