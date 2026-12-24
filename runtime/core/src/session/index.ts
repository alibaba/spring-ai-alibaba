import {
  check,
  id,
  integer,
  type Data,
  type Principal,
  type Definition,
} from "@agentrt/protocol";
import { Context, type RuntimeTransaction } from "../shared/context.js";
import { allow } from "../shared/records.js";
import { artifactList, upload, download } from "../shared/artifacts.js";

import * as execution from "../execution/index.js";
import { create, list } from "./catalog.js";
import { exportContext, importContext } from "./transfer.js";
import { placement, configurePlacement, device } from "./device.js";
import { handoff } from "./handoff.js";
import { membership } from "./members.js";
import { threadCommand } from "./threads.js";
import { events, consume } from "./events.js";
import { snapshot } from "./snapshot.js";
import { history } from "./history.js";
export { projectMessage } from "./history.js";

export async function session(
  tx: RuntimeTransaction,
  p: Principal,
  op: string,
  d: Data,
  defs: Map<string, Definition>,
) {
  allow(p.kind === "user" || p.kind === "admin");
  if (op === "list") return list(tx, p, d);
  if (op === "create") return create(tx, p, d, defs);
  const sid = id(d.sessionId, "sessionId");
  const c = await Context.open(tx, p, sid);
  const { role, sk } = c;
  const write = role === "owner" || role === "editor";
  const approve = role === "owner" || role === "approver";
  const info = {
    sessionId: sid,
    title: c.session.title,
    closed: c.session.closed,
    ...(c.session.imported && { origin: c.session.imported.context.source }),
    ...(c.session.placement && { placement: c.session.placement }),
    role,
  };
  if (op === "get") return info;

  if (op === "exportContext") return exportContext(c, d);
  if (op === "importContext") return importContext(c, d);
  if (op === "placement") return placement(c);
  if (op === "configurePlacement") return configurePlacement(c, d);
  if (op === "device") return device(c, d);
  if (op === "grant") return execution.grant(c, d);
  if (op === "handoff") return handoff(c, d);
  if (op === "members" || op === "share") return membership(c, op, d);
  if (op === "artifacts") return { items: await artifactList(c) };
  if (op === "download") return download(c, d);
  if (op === "upload") {
    allow(write && !c.session.closed);
    return upload(c, d);
  }

  const tid = id(d.threadId ?? "main", "threadId");
  const scope = d.threadId ? tid : undefined;
  if (op === "authorizeTool") return execution.authorizeTool(c, d);
  if (op === "pending") return execution.pending(c);
  if (op === "receipt") {
    const row = await tx.one(
      "SELECT subject,response FROM agentrt_receipts WHERE tenant=? AND sid=? AND scope=? AND rid=?",
      ...sk,
      "request:" + tid,
      id(d.requestId),
    );
    if (!row || row.subject !== p.subject) return { found: false };
    return { found: true, result: JSON.parse(row.response) };
  }

  if (op === "consume" || op === "ack") return consume(c, op, d, scope);
  if (op === "events") return events(c, d, scope);
  if (op === "history") return history(c, d, scope);
  if (op === "snapshot")
    return snapshot(
      c,
      info,
      write,
      approve,
      scope,
      d.includeMessages === true,
      d.windowSize === undefined ? undefined : integer(d.windowSize, 1, 250),
    );
  if (op === "checkpoints") return execution.checkpoints(c, tid, d);
  if (op === "restore") {
    allow(role === "owner");
    return c.once("request:" + tid, d.requestId, { ...d, op }, () =>
      execution.restore(c, tid, d),
    );
  }
  if (op === "jobs") return execution.jobs(c, d);
  if (op === "runs") return execution.runs(c, d, scope);
  if (op === "usage") return execution.usage(c, scope, d);
  if (op === "turn" || op === "graph")
    return execution.turnView(c, d.turnId, op === "graph", write);
  if (op === "close" || op === "openThread" || op === "fork")
    return threadCommand(c, op, d, tid, scope, write);
  if (op === "cancelBatch") {
    allow(write);
    return c.once("request:" + tid, d.requestId, { ...d, op }, () =>
      execution.cancelBatch(c, tid, d),
    );
  }
  check(op === "submit" || op === "control", "unknown session operation");
  allow(op === "control" && d.action === "approve" ? approve : write);
  return c.once("request:" + tid, d.requestId, { ...d, op }, async () => {
    return op === "submit"
      ? execution.submit(c, tid, d)
      : execution.applyControl(c, tid, d);
  });
}
