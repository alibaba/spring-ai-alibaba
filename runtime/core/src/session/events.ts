import { check, id, content, type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { bound } from "../shared/records.js";
import { cursor, parseCursor } from "../shared/cursors.js";

export async function events(c: Context, d: Data, scope?: string) {
  const { tx, sk, actor: p, sid } = c;
  const max = bound(d.limit, 200, 500);
  const after = d.cursor
    ? parseCursor(content(d.cursor), p.tenant, sid, scope)
    : 0;
  check(after >= c.floor, "read a new snapshot", "RESET_REQUIRED", 410);
  check(after <= c.seq, "future cursor");
  if (after === c.seq)
    return {
      events: [],
      cursor: cursor(p.tenant, sid, c.seq, scope),
      highWatermark: String(c.seq),
      hasMore: false,
    };
  // Bound transfer from storage as well as the SSE page. Keep the first event
  // whole even when it exceeds the budget. Null rows signal an unsent suffix.
  const rows = await tx.rows(
    `WITH page AS (
       SELECT seq,payload FROM agentrt_events WHERE tenant=? AND sid=? AND seq>?
       ${scope ? " AND (tid=? OR tid IS NULL)" : ""}
       ORDER BY seq LIMIT ?
     )
     SELECT CASE WHEN row_number() OVER (ORDER BY seq)=1 OR
         sum(octet_length(payload)) OVER (ORDER BY seq)<=524288
       THEN payload END AS payload FROM page ORDER BY seq`,
    ...sk,
    after,
    ...(scope ? [scope] : []),
    max,
  );
  const events = rows
    .filter((row) => row.payload !== null)
    .map((row) => {
      const e = JSON.parse(row.payload);
      e.cursor = cursor(p.tenant, sid, Number(e.seq), scope);
      return e;
    });
  const end =
    events.length < rows.length || events.length === max
      ? Number(events.at(-1).seq)
      : c.seq;
  return {
    events,
    cursor: cursor(p.tenant, sid, end, scope),
    highWatermark: String(c.seq),
    hasMore: end < c.seq,
  };
}

// Delivery is at least once. Only a successful consumer advances its own durable cursor.
export async function consume(c: Context, op: string, d: Data, scope?: string) {
  const name = id(d.consumer, "consumer");
  const keys = [...c.sk, c.actor.subject, scope ?? "", name];
  const previous = Number(
    (
      await c.tx.one(
        "SELECT position FROM agentrt_consumers WHERE tenant=? AND sid=? AND subject=? AND tid=? AND name=?",
        ...keys,
      )
    )?.position ?? 0,
  );
  if (op === "consume") {
    const start = cursor(c.tenant, c.sid, previous, scope);
    return {
      ...(await events(c, { cursor: start, limit: d.limit }, scope)),
      previous: start,
    };
  }
  const next = parseCursor(content(d.cursor), c.tenant, c.sid, scope);
  check(next <= c.seq, "future cursor");
  if (next > previous) {
    check(
      d.previous === cursor(c.tenant, c.sid, previous, scope) ||
        (d.reset === true && previous < c.floor && next >= c.floor),
      "subscription changed",
      "CONFLICT",
      409,
    );
    await c.tx.exec(
      `INSERT INTO agentrt_consumers(tenant,sid,subject,tid,name,position) VALUES(?,?,?,?,?,?)
    ON CONFLICT(tenant,sid,subject,tid,name) DO UPDATE SET position=excluded.position WHERE agentrt_consumers.position<excluded.position`,
      ...keys,
      next,
    );
  }
  return { cursor: cursor(c.tenant, c.sid, Math.max(next, previous), scope) };
}
