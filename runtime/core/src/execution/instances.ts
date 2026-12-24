import {
  check,
  id,
  integer,
  type Principal,
  type Data,
} from "@agentrt/protocol";
import type { RuntimeTransaction } from "../shared/context.js";
import { allow, conflict } from "../shared/records.js";

// Liveness limits new admissions only. A process that misses a heartbeat
// still has to finish or lose each separately fenced execution lease.
const lifetime = 15000;
export async function presence(tx: RuntimeTransaction, p: Principal, d: Data) {
  allow(
    (p.kind === "worker" || p.kind === "hands") && p.dispatch === "rocketmq",
  );
  const instance = id(d.instanceId);
  const capacity = integer(d.capacity, 1, 1024);
  const version = id(d.version);
  const agent = p.kind === "worker";
  const harness = agent ? id(d.harness) : undefined;
  if (agent) allow(!p.harnesses || p.harnesses.includes(harness!));
  const profile = JSON.stringify({
    version,
    harness,
    stateVersion: agent ? id(d.stateVersion) : undefined,
    target: agent ? undefined : id(p.target),
    queues: p.queues,
    capabilities: p.capabilities,
    modelRoutes: p.modelRoutes,
  });
  const changed = await tx.exec(
    `INSERT INTO agentrt_workers(tenant,instance_id,subject,role,profile,capacity,heartbeat,expires)
    VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(tenant,instance_id) DO UPDATE SET
      heartbeat=excluded.heartbeat,expires=excluded.expires,capacity=excluded.capacity
    WHERE agentrt_workers.subject=excluded.subject AND agentrt_workers.role=excluded.role AND agentrt_workers.profile=excluded.profile`,
    p.tenant,
    instance,
    p.subject,
    p.kind,
    profile,
    capacity,
    tx.now,
    d.offline === true ? tx.now : tx.now + lifetime,
  );
  conflict(changed, "Use a new instance ID after changing identity or version");
  const row = await tx.one(
    `SELECT draining FROM agentrt_workers WHERE tenant=? AND instance_id=?`,
    p.tenant,
    instance,
  );
  const drain = await tx.one(
    "SELECT 1 FROM agentrt_drains WHERE tenant=? AND subject=?",
    p.tenant,
    p.subject,
  );
  return { heartbeatMs: lifetime / 3, draining: !!row.draining || !!drain };
}

export async function instanceSlot(
  tx: RuntimeTransaction,
  p: Principal,
  d: Data,
) {
  if (p.dispatch !== "rocketmq") return {};
  const instance = id(d.instanceId);
  const row = await tx.one(
    `SELECT profile,capacity,expires,draining FROM agentrt_workers
    WHERE tenant=? AND instance_id=? AND subject=? AND role=?` +
      (tx.pg ? " FOR UPDATE" : ""),
    p.tenant,
    instance,
    p.subject,
    p.kind,
  );
  if (!row || row.expires <= tx.now || row.draining) return null;
  const profile = JSON.parse(row.profile);
  if (p.kind === "worker") {
    if (
      profile.harness !== d.harness ||
      profile.stateVersion !== d.stateVersion
    )
      return null;
  } else if (profile.target !== p.target) return null;
  const table = p.kind === "worker" ? "agentrt_turns" : "agentrt_calls";
  const count = await tx.one(
    `SELECT COUNT(*) AS n FROM ${table} WHERE tenant=? AND worker_instance=? AND due>?`,
    p.tenant,
    instance,
    tx.now,
  );
  if (Number(count.n) >= row.capacity) return null;
  return profile as Data;
}

export async function instances(tx: RuntimeTransaction, tenant: string) {
  const rows = await tx.rows(
    `SELECT w.*,
    (SELECT COUNT(*) FROM agentrt_turns t WHERE t.tenant=w.tenant AND t.worker_instance=w.instance_id AND t.due>?) +
    (SELECT COUNT(*) FROM agentrt_calls c WHERE c.tenant=w.tenant AND c.worker_instance=w.instance_id AND c.due>?) AS busy,
    d.subject AS pool_drain FROM agentrt_workers w LEFT JOIN agentrt_drains d
    ON w.tenant=d.tenant AND w.subject=d.subject WHERE w.tenant=? ORDER BY w.instance_id`,
    tx.now,
    tx.now,
    tenant,
  );
  return rows.map((r) => {
    const online = r.expires > tx.now,
      draining = !!(r.draining || r.pool_drain),
      busy = Number(r.busy);
    return {
      instanceId: r.instance_id,
      subject: r.subject,
      role: r.role,
      ...JSON.parse(r.profile),
      heartbeat: r.heartbeat,
      expires: r.expires,
      online,
      draining,
      capacity: r.capacity,
      busy,
      free: online && !draining ? Math.max(0, r.capacity - busy) : 0,
    };
  });
}

export async function drainInstance(
  tx: RuntimeTransaction,
  p: Principal,
  d: Data,
) {
  check(typeof d.enabled === "boolean", "enabled required");
  const changed = await tx.exec(
    "UPDATE agentrt_workers SET draining=? WHERE tenant=? AND instance_id=? AND subject=?",
    d.enabled ? 1 : 0,
    p.tenant,
    id(d.instanceId),
    id(d.subject),
  );
  check(changed, "Worker instance not found", "NOT_FOUND", 404);
  return { subject: d.subject, instanceId: d.instanceId, draining: d.enabled };
}
