import type { Data } from "@agentrt/protocol";
import type { Context } from "../shared/context.js";
import { hash, type Thread } from "../shared/records.js";
import type { Turn } from "./records.js";

// Lease and asynchronous signals/call receipts are live facts. Never roll them
// back to the instant the Harness checkpoint was written.
const depthLimit = 12;
function state(t: Turn, th: Thread) {
  return {
    checkpoint: t.checkpoint,
    ...(t.program && { program: t.program }),
    appState: th.appState,
    pending: t.pending,
    applied: t.applied,
    operation: t.operation ?? null,
    waitOperation: t.waitOperation ?? null,
    step: t.step,
    stepId: t.stepId ?? null,
  };
}
function identity(th: Thread, t: Turn) {
  return hash([
    th.definition,
    t.threadId,
    t.turnId,
    t.subject,
    t.input,
    t.business,
    ...(t.placement ? [t.placement] : []),
  ]);
}
export async function appendStep(
  c: Context,
  t: Turn,
  th: Thread,
  kind: string,
  metadata: Data,
) {
  const prev = t.journal;
  const base = !prev || prev.depth >= depthLimit;
  const delta: Data = {},
    fields: Record<string, string> = {};
  for (const [k, v] of Object.entries(state(t, th))) {
    fields[k] = hash(v);
    if (base || prev.fields[k] !== fields[k]) delta[k] = v;
  }
  const frame = {
    version: 1,
    identity: identity(th, t),
    revision: t.revision,
    previous: base ? null : prev.digest,
    delta,
    metadata,
  };
  const digest = hash([c.seq, t.runId, kind, frame]);
  await c.tx.exec(
    "INSERT INTO agentrt_steps(tenant,sid,turn_id,seq,run_id,kind,payload) VALUES(?,?,?,?,?,?,?)",
    ...c.sk,
    t.turnId,
    c.seq,
    t.runId!,
    kind,
    JSON.stringify(frame),
  );
  t.journal = {
    base: base ? c.seq : prev.base,
    head: c.seq,
    digest,
    depth: base ? 1 : prev.depth + 1,
    fields,
  };
}
export async function recover(c: Context, t: Turn, th: Thread) {
  const tail = t.journal;
  if (!tail || tail.depth < 1 || tail.depth > depthLimit) return false;
  const rows = await c.tx.rows(
    "SELECT seq,run_id,kind,payload FROM agentrt_steps WHERE tenant=? AND sid=? AND turn_id=? AND seq>=? AND seq<=? ORDER BY seq LIMIT 13",
    ...c.sk,
    t.turnId,
    tail.base,
    tail.head,
  );
  if (
    rows.length !== tail.depth ||
    Number(rows[0]?.seq) !== tail.base ||
    Number(rows.at(-1)?.seq) !== tail.head
  )
    return false;
  let digest: string | null = null;
  const reconstructed: Data = Object.create(null);
  const expected = identity(th, t);
  let revision = 0;
  for (const row of rows) {
    let f;
    try {
      f = JSON.parse(row.payload);
    } catch {
      return false;
    }
    if (
      f?.version !== 1 ||
      f.identity !== expected ||
      f.previous !== digest ||
      !f.delta
    )
      return false;
    digest = hash([Number(row.seq), row.run_id, row.kind, f]);
    revision = f.revision;
    Object.assign(reconstructed, f.delta);
  }
  if (digest !== tail.digest || revision !== t.revision) return false;
  if (!!reconstructed.program !== !!tail.fields.program) return false;
  if (reconstructed.program) t.program = reconstructed.program;
  for (const key of Object.keys(state(t, th))) {
    if (
      !Object.hasOwn(reconstructed, key) ||
      hash(reconstructed[key]) !== tail.fields[key]
    )
      return false;
  }
  t.checkpoint = reconstructed.checkpoint;
  th.appState = reconstructed.appState;
  t.pending = reconstructed.pending;
  t.applied = reconstructed.applied;
  t.operation = reconstructed.operation ?? undefined;
  t.waitOperation = reconstructed.waitOperation ?? undefined;
  t.step = reconstructed.step;
  t.stepId = reconstructed.stepId ?? undefined;
  return true;
}
