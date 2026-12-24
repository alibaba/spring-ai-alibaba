import {
  check,
  integer,
  id,
  content,
  type Data,
  type Principal,
  type Definition,
} from "@agentrt/protocol";
import { Context, type RuntimeTransaction } from "../shared/context.js";
import {
  hash,
  conflict,
  allow,
  bound,
  type Session,
} from "../shared/records.js";
import { validateDefinition } from "../shared/definition.js";
import { restoreObservable } from "../shared/observable.js";
import { forkState, requireIdle } from "../execution/index.js";

export async function list(tx: RuntimeTransaction, p: Principal, d: Data) {
  allow(!p.platform);
  const limit = bound(d.limit, 100, 500);
  // Exclude platform-only sessions before applying the page limit.
  const visible =
    p.kind !== "user"
      ? ""
      : tx.pg
        ? " AND (s.payload::json->'grant') IS NULL"
        : " AND json_extract(s.payload,'$.grant') IS NULL";
  const rows = await tx.rows(
    "SELECT s.sid,s.payload,m.role FROM agentrt_sessions s JOIN agentrt_members m ON m.tenant=s.tenant AND s.sid=m.sid WHERE m.tenant=? AND m.subject=? AND s.sid>?" +
      visible +
      " ORDER BY s.sid LIMIT ?",
    p.tenant,
    p.subject,
    d.after ?? "",
    limit + 1,
  );
  return {
    items: rows.slice(0, limit).map(({ sid, payload, role }) => {
      const { title, createdAt, closed } = JSON.parse(payload);
      return { sessionId: sid, title, createdAt, closed, role };
    }),
    ...(rows.length > limit && { nextCursor: rows[limit - 1].sid }),
  };
}
export async function create(
  tx: RuntimeTransaction,
  p: Principal,
  d: Data,
  defs: Map<string, Definition>,
) {
  if (p.kind === "user" && p.agentIds)
    allow(p.agentIds.includes(d.agentId ?? "default"));
  const sid = id(d.sessionId, "sessionId");
  conflict(
    !(await tx.one(
      "SELECT 1 FROM agentrt_tombstones WHERE tenant=? AND sid=?",
      p.tenant,
      sid,
    )),
    "session retired",
  );
  const fingerprint = hash(d);
  if (p.platform) allow(d.definition && !d.agentId);
  const s: Session = {
    owner: p.subject,
    title: content(d.title ?? "New session", "title", 256),
    createdAt: tx.now,
    closed: false,
    fingerprint,
    ...(p.platform
      ? { grant: { generation: 0, allowed: false, until: 0 } }
      : {}),
  };
  const created = await tx.exec(
    "INSERT INTO agentrt_sessions(tenant,sid,seq,payload) VALUES(?,?,0,?) ON CONFLICT DO NOTHING",
    p.tenant,
    sid,
    JSON.stringify(s),
  );
  if (created) {
    await tx.exec(
      "INSERT INTO agentrt_members(tenant,sid,subject,role) VALUES(?,?,?,?)",
      p.tenant,
      sid,
      p.subject,
      "owner",
    );
    const c = await Context.open(tx, p, sid);
    if (d.definition) allow(p.kind === "admin" || p.platform);
    const definition = d.definition ?? defs.get(id(d.agentId ?? "default"));
    check(definition, "unknown Agent");
    if (d.expectedAgentVersion !== undefined)
      conflict(
        d.expectedAgentVersion === definition.version,
        "Agent version changed",
      );
    let seed: Awaited<ReturnType<typeof forkState>> | undefined;
    if (d.fork !== undefined) {
      allow(p.platform && d.fork.source !== sid);
      const origin = await Context.open(tx, p, id(d.fork.source));
      allow(origin.session.owner === p.subject && origin.permit() === "active");
      const source = await origin.thread("main");
      conflict(
        hash(source.definition) === hash(definition),
        "incompatible fork",
      );
      await requireIdle(origin);
      const position = integer(d.fork.position, 0, Number.MAX_SAFE_INTEGER);
      // A platform can also fork the current idle snapshot before the first Turn.
      seed = await forkState(
        origin,
        source,
        position === origin.seq ? undefined : position,
      );
    }
    await c.saveThread(
      {
        threadId: "main",
        definition: validateDefinition(definition),
        closed: false,
        checkpoint: seed?.checkpoint ?? {},
        epoch: 0,
        appState: seed?.appState ?? {},
      },
      true,
    );
    await c.event("session.created", {
      title: s.title,
      agentId: definition.id,
      version: definition.version,
    });
    if (seed?.publicState?.version)
      await restoreObservable(c, "main", seed.publicState);
  } else {
    const c = await Context.open(tx, p, sid);
    conflict(
      c.session.owner === p.subject && c.session.fingerprint === fingerprint,
      "session identity already exists",
    );
  }
  return { sessionId: sid, threadId: "main" };
}
