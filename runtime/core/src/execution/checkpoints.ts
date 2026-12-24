import { observable, restoreObservable } from "../shared/observable.js";
import {
  check,
  id,
  integer,
  type Data,
  type ObservableState,
} from "@agentrt/protocol";
import type { Context } from "../shared/context.js";
import {
  allow,
  bound,
  conflict,
  hash,
  NEVER,
  type Thread,
} from "../shared/records.js";
import { type Turn } from "./records.js";

export function hasTurns(c: Context, activeOnly: boolean, threadId?: string) {
  return c.tx.one(
    "SELECT 1 FROM agentrt_turns WHERE tenant=? AND sid=?" +
      (activeOnly ? " AND active=1" : "") +
      (threadId ? " AND tid=?" : "") +
      " LIMIT 1",
    ...c.sk,
    ...(threadId ? [threadId] : []),
  );
}

export async function requireIdle(c: Context, threadId?: string) {
  conflict(!(await hasTurns(c, true, threadId)), "unfinished turns");
}

type State = Pick<Thread, "checkpoint" | "appState"> & {
  publicState?: ObservableState;
};

async function capture(c: Context, th: Thread): Promise<State> {
  return {
    checkpoint: th.checkpoint,
    appState: th.appState,
    publicState: await observable(c, th.threadId),
  };
}

// A version is a settled Thread baseline, not a Worker attempt. Live recovery
// always uses the Turn journal and lease. No Worker identity is ever restored.
async function save(c: Context, th: Thread, turnId?: string) {
  const state = await capture(c, th);
  await c.tx.exec(
    "INSERT INTO agentrt_checkpoints(tenant,sid,tid,position,turn_id,created,fingerprint,payload) VALUES(?,?,?,?,?,?,?,?)",
    ...c.sk,
    th.threadId,
    c.seq,
    turnId ?? null,
    c.now,
    "v2:" + hash(th.definition),
    JSON.stringify(state),
  );
}
export async function settle(c: Context, t: Turn) {
  // A canceled queued Turn never owned the Thread and may be behind a live Turn.
  if (!t.epoch) return;
  const th = await c.thread(t.threadId);
  if (!th.parent) await save(c, th, t.turnId);
}
async function head(c: Context, tid: string) {
  const row = await c.tx.one(
    "SELECT MAX(position) AS latest FROM agentrt_checkpoints WHERE tenant=? AND sid=? AND tid=?",
    ...c.sk,
    tid,
  );
  return Number(row?.latest ?? 0);
}
export async function checkpoints(c: Context, tid: string, d: Data) {
  const active = !!(await c.tx.one(
    "SELECT 1 FROM agentrt_turns WHERE tenant=? AND sid=? AND active=1 LIMIT 1",
    ...c.sk,
  ));
  const th = await c.thread(tid);
  const fingerprint = hash(th.definition);
  const publicVersion = (await observable(c, tid)).version;
  const blocked =
    c.role !== "owner" || c.permit() !== "active" || th.parent
      ? "unauthorized"
      : c.session.closed || th.closed
        ? "closed"
        : active
          ? "unfinished_turns"
          : undefined;
  const rows = await c.tx.rows(
    "SELECT position,turn_id,created,fingerprint FROM agentrt_checkpoints WHERE tenant=? AND sid=? AND tid=? AND position>? ORDER BY position LIMIT ?",
    ...c.sk,
    tid,
    integer(d.after ?? 0, 0, NEVER),
    bound(d.limit, 100, 500),
  );
  return {
    headPosition: await head(c, tid),
    items: rows.map((row) => {
      const reason =
        blocked ??
        (row.fingerprint === "v2:" + fingerprint
          ? undefined
          : row.fingerprint !== fingerprint
            ? "definition_changed"
            : publicVersion
              ? "missing_public_state"
              : undefined);
      return {
        position: Number(row.position),
        turnId: row.turn_id ?? undefined,
        createdAt: Number(row.created),
        canRestore: !reason,
        reason,
      };
    }),
  };
}

async function load(c: Context, th: Thread, position: number): Promise<State> {
  const row = await c.tx.one(
    "SELECT fingerprint,payload FROM agentrt_checkpoints WHERE tenant=? AND sid=? AND tid=? AND position=?",
    ...c.sk,
    th.threadId,
    position,
  );
  conflict(
    row &&
      [hash(th.definition), "v2:" + hash(th.definition)].includes(
        row.fingerprint,
      ),
    "missing or incompatible checkpoint",
  );
  return JSON.parse(row.payload);
}
export async function forkState(
  c: Context,
  th: Thread,
  position?: number,
): Promise<State> {
  allow(c.permit() === "active" && !th.parent);
  conflict(!c.session.closed && !th.closed, "closed");
  await requireIdle(c, th.threadId);
  if (position === undefined) return capture(c, th);
  const state = await load(c, th, integer(position, 0, NEVER));
  conflict(
    state.publicState || !(await observable(c, th.threadId)).version,
    "checkpoint predates public state capture",
  );
  return state;
}
export async function restore(c: Context, tid: string, d: Data) {
  allow(c.permit() === "active");
  const th = await c.thread(tid);
  allow(!th.parent);
  conflict(!c.session.closed && !th.closed, "closed");
  await requireIdle(c);
  const expected = integer(d.expectedPosition, 0, NEVER);
  conflict(expected === (await head(c, tid)), "checkpoint head changed");
  const position = integer(d.position, 1, NEVER);
  const state = await load(c, th, position);
  th.checkpoint = state.checkpoint;
  th.appState = state.appState;
  await c.saveThread(th);
  await restoreObservable(c, tid, state.publicState);
  await c.event(
    "thread.restored",
    { sourcePosition: position, previousPosition: expected },
    undefined,
    tid,
  );
  await save(c, th);
  return {
    threadId: tid,
    position: c.seq,
    sourcePosition: position,
    requestId: d.requestId,
  };
}

export async function completedHistory(c: Context, d: Data) {
  const args: (string | number)[] = [...c.sk];
  let filter = "";
  if (d.turnIds !== undefined) {
    check(
      Array.isArray(d.turnIds) && d.turnIds.length <= 32,
      "invalid selection",
    );
    if (!d.turnIds.length) filter = " AND 1=0";
    else {
      filter = " AND turn_id IN (" + d.turnIds.map(() => "?").join(",") + ")";
      args.push(...d.turnIds.map((key: unknown) => id(key)));
    }
  }
  const limit = d.turnIds === undefined ? integer(d.limit ?? 8, 1, 32) : 32;
  const entries = await c.tx.rows(
    "SELECT payload FROM agentrt_turns WHERE tenant=? AND sid=? AND tid='main' AND status='succeeded'" +
      filter +
      " ORDER BY ordinal DESC LIMIT ?",
    ...args,
    limit,
  );
  conflict(
    !d.turnIds || d.turnIds.length === entries.length,
    "selection contains unavailable turns",
  );
  return entries.reverse().map((r) => {
    const { turnId, input, output } = JSON.parse(r.payload);
    return { turnId, input, output };
  });
}
