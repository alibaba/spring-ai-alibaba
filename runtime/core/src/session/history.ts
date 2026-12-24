import {
  check,
  content,
  type Data,
  type EventRecord,
  type HistoryPage,
  type SessionMessage,
} from "@agentrt/protocol";
import type { Context } from "../shared/context.js";
import { cursor, parseCursor } from "../shared/cursors.js";
import { bound } from "../shared/records.js";

// Only committed, conversation-visible information belongs in history. Tool payloads,
// Harness state, leases, model attempts and live previews have separate access rules.
function message(e: EventRecord): SessionMessage | undefined {
  const { turnId, threadId, seq, data } = e;
  if (!turnId || !threadId) return;
  const base = {
    turnId,
    threadId,
    sequence: seq,
    createdAt: e.at,
    messageId: "message:" + seq,
  };
  switch (e.type) {
    case "turn.accepted":
      return {
        ...base,
        messageId: data.messageId,
        inputRevision: data.inputRevision,
        role: "user",
        text: data.input,
        subject: data.subject,
      };
    case "control.applied":
      if (
        ["steer", "inject"].includes(data.action) &&
        typeof data.input === "string"
      )
        return {
          ...base,
          role: "user",
          text: data.input,
          inputKind: data.action,
          requestId: data.requestId,
          subject: data.subject,
        };
      return;
    case "turn.succeeded":
      if (typeof data.output === "string")
        return { ...base, role: "assistant", text: data.output };
      return;
    case "tool.succeeded":
    case "tool.failed":
    case "tool.canceled":
      return {
        ...base,
        role: "tool",
        executionId: data.executionId,
        name: data.name,
        status: data.status,
        resultId: data.resultId,
      };
  }
}

// Synchronous projection in the same transaction. Event retention must not truncate history.
export async function projectMessage(c: Context, e: EventRecord) {
  if (e.type === "message.edit" || e.type === "message.withdraw") {
    const keys = [...c.sk, e.data.sequence];
    const row = await c.tx.one(
      "SELECT payload FROM agentrt_messages WHERE tenant=? AND sid=? AND seq=?",
      ...keys,
    );
    const prior = row ? JSON.parse(row.payload) : null;
    check(
      prior?.messageId === e.data.messageId && prior.turnId === e.turnId,
      "message projection missing",
    );
    if (e.type === "message.withdraw")
      await c.tx.exec(
        "DELETE FROM agentrt_messages WHERE tenant=? AND sid=? AND seq=?",
        ...keys,
      );
    else
      await c.tx.exec(
        "UPDATE agentrt_messages SET payload=? WHERE tenant=? AND sid=? AND seq=?",
        JSON.stringify({
          ...prior,
          text: e.data.input,
          inputRevision: e.data.inputRevision,
        }),
        ...keys,
      );
    return;
  }
  const m = message(e);
  if (m)
    await c.tx.exec(
      "INSERT INTO agentrt_messages(tenant,sid,seq,tid,payload) VALUES(?,?,?,?,?)",
      ...c.sk,
      Number(m.sequence),
      m.threadId,
      JSON.stringify(m),
    );
}

export async function history(
  c: Context,
  d: Data,
  scope?: string,
): Promise<HistoryPage> {
  const limit = bound(d.limit, 100, 500);
  const reverse = d.direction === "backward";
  check(
    !d.direction || ["forward", "backward"].includes(d.direction),
    "invalid direction",
  );
  const stream = reverse ? "reverse" : "history";
  const after =
    d.cursor == null
      ? reverse
        ? c.seq + 1
        : 0
      : parseCursor(content(d.cursor), c.tenant, c.sid, scope, stream);
  check(after <= c.seq + Number(reverse), "future cursor");
  const rows = await c.tx.rows<{ payload: string }>(
    "SELECT payload FROM agentrt_messages WHERE tenant=? AND sid=? AND seq" +
      (reverse ? "<?" : ">?") +
      (scope ? " AND tid=?" : "") +
      (reverse ? " ORDER BY seq DESC LIMIT ?" : " ORDER BY seq LIMIT ?"),
    ...c.sk,
    after,
    ...(scope ? [scope] : []),
    limit + 1,
  );
  const items: SessionMessage[] = rows
    .slice(0, limit)
    .map((r) => JSON.parse(r.payload));
  const hasMore = rows.length > limit;
  return {
    items,
    hasMore,
    cursor: hasMore
      ? cursor(c.tenant, c.sid, Number(items.at(-1)!.sequence), scope, stream)
      : null,
  };
}
