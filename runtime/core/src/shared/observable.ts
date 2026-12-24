import {
  applyStateChange,
  type ObservableState,
  type StateChange,
} from "@agentrt/protocol";
import type { Context } from "./context.js";
import { conflict } from "./records.js";

export async function observable(
  c: Context,
  threadId: string,
): Promise<ObservableState> {
  const row = await c.tx.one(
    "SELECT payload FROM agentrt_observable WHERE tenant=? AND sid=? AND tid=?",
    ...c.sk,
    threadId,
  );
  return row ? JSON.parse(row.payload) : { version: 0, value: {} };
}
export async function publish(
  c: Context,
  turnId: string | undefined,
  threadId: string,
  change: StateChange,
) {
  const state = await observable(c, threadId);
  conflict(state.version === change?.baseVersion, "observable state changed");
  const next = applyStateChange(state, change);
  await c.tx.exec(
    "INSERT INTO agentrt_observable(tenant,sid,tid,payload) VALUES(?,?,?,?) ON CONFLICT(tenant,sid,tid) DO UPDATE SET payload=excluded.payload",
    ...c.sk,
    threadId,
    JSON.stringify(next),
  );
  await c.event(
    "state.patch",
    { baseVersion: state.version, version: next.version, patch: change.patch },
    turnId ? { threadId, turnId } : undefined,
    threadId,
  );
  return next;
}

// Explicit restore and fork are new writes. Never reuse a version observed by
// another subscriber or copy the source thread's counter into a new branch.
export async function restoreObservable(
  c: Context,
  threadId: string,
  source?: ObservableState,
) {
  const current = await observable(c, threadId);
  if (!source?.version && !current.version) return;
  conflict(source, "checkpoint predates public state capture");
  await publish(c, undefined, threadId, {
    baseVersion: current.version,
    patch: [{ op: "replace", path: "", value: source.value }],
  });
}
