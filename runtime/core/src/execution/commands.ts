import { check, integer, id, obj, type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { cursor } from "../shared/cursors.js";
import { conflict, allow, uuid, type Thread } from "../shared/records.js";
import { visible, type Turn } from "./records.js";
import { saveTurn, readTurn } from "./store.js";
import { taskBudget } from "./task-budget.js";
import { enqueue } from "./turn.js";
import { control, cancel } from "./control.js";

export async function grant(c: Context, d: Data) {
  const { tx, actor: p, sk } = c;
  allow(p.platform && c.session.owner === p.subject && c.session.grant);
  const prior = c.session.grant;
  const generation = integer(d.generation, 1, Number.MAX_SAFE_INTEGER);
  const until = integer(d.until, 0, Number.MAX_SAFE_INTEGER);
  check(
    typeof d.allowed === "boolean" && until <= c.now + 86400000,
    "invalid execution grant",
  );
  if (generation === prior.generation)
    conflict(
      until === prior.until && prior.allowed === d.allowed,
      "grant generation reused",
    );
  if (generation <= prior.generation) return { generation: prior.generation };
  c.session.grant = { generation, allowed: d.allowed, until };
  await c.event("session.grant_changed", {
    generation,
    allowed: d.allowed,
    until,
  });
  if (c.permit() === "active") {
    for (const row of await tx.rows(
      "SELECT payload FROM agentrt_turns WHERE tenant=? AND sid=? AND active=1",
      ...sk,
    )) {
      const t: Turn = JSON.parse(row.payload);
      if (t.status === "waiting" && t.reason === "execution_grant") {
        t.due = c.now;
        t.status = "queued";
        delete t.reason;
        await saveTurn(c, t);
        await c.event("turn.resumed", visible(t), t);
      }
    }
  }
  return { generation };
}

export async function submit(c: Context, tid: string, d: Data) {
  const { actor: p, sk, tx } = c;
  const th = await c.thread(tid);
  allow(c.permit() === "active");
  if (d.expectedPlacementRevision !== undefined)
    conflict(d.expectedPlacementRevision === (c.session.placement?.revision ?? 0), "execution placement changed");
  if (d.expectedAgentVersion !== undefined)
    conflict(
      d.agentId === th.definition.id &&
        d.expectedAgentVersion === th.definition.version,
      "Session bound to a different Agent definition",
    );
  if (d.turnId !== undefined)
    allow(p.platform && /^[a-f0-9]{64}$/.test(id(d.turnId)));
  if (d.turnId !== undefined)
    conflict(
      !(await tx.one(
        "SELECT 1 FROM agentrt_turns WHERE tenant=? AND sid=? AND turn_id=?",
        ...sk,
        d.turnId,
      )),
      "turn identity conflict",
    );
  const start = cursor(c.tenant, c.sid, c.seq, d.threadId ? tid : undefined);
  const handler =
    d.handler === undefined ? undefined : id(d.handler, "handler");
  const spec =
    handler && Object.hasOwn(th.definition.handlers ?? {}, handler)
      ? th.definition.handlers?.[handler]
      : undefined;
  check(!handler || spec, "unknown handler");
  const row = await tx.one(
    "SELECT payload FROM agentrt_turns WHERE tenant=? AND sid=? AND tid=? AND active=1 ORDER BY ordinal LIMIT 1",
    ...sk,
    tid,
  );
  const current: Turn | undefined = row ? JSON.parse(row.payload) : undefined;
  let target: Thread = th;
  let participantOf: Turn["participantOf"];
  if (current && spec?.concurrency === "reject") {
    const messageId = uuid();
    await c.event("message.rejected", { messageId, handler }, current);
    return {
      requestId: d.requestId,
      messageId,
      turnId: current.turnId,
      cursor: start,
      status: "rejected",
      disposition: "rejected",
    };
  }
  if (current && spec?.concurrency === "join") {
    conflict(
      !current.participantOf &&
        !current.deferred &&
        !["canceling", "interrupted", "paused"].includes(current.status) &&
        (current.participants?.length ?? 0) < 64,
      "not accepting participants",
    );
    conflict(!d.turnId, "a joined message cannot reserve a Turn");
    participantOf = { turnId: current.turnId, threadId: tid };
    target = {
      threadId: uuid(),
      definition: th.definition,
      closed: false,
      epoch: 0,
      checkpoint: {},
      appState: {},
      parent: { ...participantOf, mode: "participant" },
    };
    await c.saveThread(target, true);
  }
  const t = await enqueue(
    c,
    target,
    d.input,
    obj(d.business ?? {}),
    p.subject,
    undefined,
    d.expiresAt,
    d.maxModelCalls,
    d.turnId,
    d.maxTokensPerTurn,
    { handler, participantOf, taskBudget: await taskBudget(c, d) },
  );
  if (current && participantOf) {
    (current.participants ??= []).push(t.turnId);
    await saveTurn(c, current);
    await c.event(
      "participant.joined",
      {
        messageId: t.messageId,
        participantId: t.turnId,
        threadId: t.threadId,
        handler,
      },
      current,
    );
  }
  return {
    turnId: participantOf?.turnId ?? t.turnId,
    requestId: d.requestId,
    status: "accepted",
    cursor: start,
    messageId: t.messageId,
    ...(participantOf ? { participantId: t.turnId } : {}),
    disposition: participantOf ? "joined" : current ? "queued" : "started",
  };
}
export async function applyControl(c: Context, tid: string, d: Data) {
  const t = await readTurn(c, d.turnId);
  conflict(t.threadId === tid);
  return control(c, t, d);
}

export async function cancelBatch(c: Context, tid: string, d: Data) {
  check(
    Array.isArray(d.turnIds) && d.turnIds.length > 0 && d.turnIds.length <= 100,
    "invalid batch size",
  );
  const ids = [...new Set<string>(d.turnIds)];
  for (const key of ids) {
    const turn = await readTurn(c, id(key));
    allow(
      turn.threadId === tid &&
        (c.role === "owner" || c.actor.subject === turn.subject),
    );
    await cancel(c, turn);
  }
  return { turnIds: ids, requestId: d.requestId };
}
