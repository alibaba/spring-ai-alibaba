import { check, id, type Data, type Principal } from "@saa/protocol";
import { Context, type RuntimeTransaction } from "../shared/context.js";
import { NEVER, conflict, allow } from "../shared/records.js";
import { visible } from "./records.js";
import { upload } from "../shared/artifacts.js";
import { saveTurn, readTurn } from "./store.js";
import { release } from "./turn.js";
import { owns, authorizeDefinition, claim } from "./scheduler.js";
import { commit } from "./commit.js";

export async function worker(
  tx: RuntimeTransaction,
  p: Principal,
  op: string,
  d: Data,
  lease: number,
) {
  allow(p.kind === "worker");
  if (
    op === "claim" &&
    (await tx.one(
      "SELECT 1 FROM saa_drains WHERE tenant=? AND subject=?",
      p.tenant,
      p.subject,
    ))
  )
    return { draining: true };
  if (op === "claim") return claim(tx, p, d, lease);
  if (op === "capabilities")
    return {
      harnesses: p.harnesses,
      agentIds: p.agentIds,
      modelRoutes: p.modelRoutes,
      leaseMs: lease,
    };
  const c = await Context.open(tx, p, id(d.sessionId));
  const t = await readTurn(c, d.turnId);
  const thread = await c.thread(t.threadId);
  authorizeDefinition(p, thread);
  const model = p.workerRole === "model";
  if (model)
    allow(
      thread.definition.modelExecution === "worker" &&
        op !== "artifact" &&
        (op !== "context" || d.kind === "model"),
    );
  if (c.permit() === "expired" && t.status === "running") {
    owns(c, t, d);
    release(t);
    t.status = "waiting";
    t.reason = "execution_grant";
    t.due = NEVER;
    await saveTurn(c, t);
    await c.event("turn.waiting", visible(t), t);
    return { work: null, status: t.status, stop: true };
  }
  if (
    (c.permit() === "revoked" || !(await c.canRun(t.subject))) &&
    t.status === "running"
  ) {
    owns(c, t, d);
    release(t);
    t.status = "interrupted";
    t.reason = "authorization_required";
    t.due = NEVER;
    await saveTurn(c, t);
    await c.event("turn.interrupted", visible(t), t);
    return { work: null, status: t.status, stop: true };
  }
  if (op === "commit") {
    return c.once("step:" + t.turnId, d.commitId, d, async () => {
      allow(model === !!(t.modelWorker && t.phase === "model"));
      return commit(c, t, thread, { ...d, leaseMs: lease });
    });
  }
  allow(model === !!(t.modelWorker && t.phase === "model"));
  owns(c, t, d);
  if (op === "context") {
    conflict(
      t.revision === d.revision &&
        ((d.kind === "model" && t.phase === "model") ||
          (d.kind === "knowledge" && t.phase === "ready")),
      "wrong step",
    );
    const def = thread.definition;
    return {
      metadata: def.metadata,
      model: def.model,
      subject: t.subject,
      input: t.input,
      step: t.step + 1,
    };
  }
  if (op === "artifact") return upload(c, d, t);
  if (op === "preview") {
    conflict(
      t.phase === "model" && d.revision === t.revision,
      "preview outside active inference",
    );
    return {
      accepted: true,
      messageId: t.operation?.operationId,
      attempt: t.attempt,
      revision: t.revision,
    };
  }
  check(op === "renew", "invalid Worker operation");
  t.due = t.deadline = c.now + lease;
  await saveTurn(c, t);
  return { deadline: t.deadline, controls: model ? [] : t.controls };
}
