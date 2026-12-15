import { id, integer, type Principal, type Data } from "@saa/protocol";
import { queueObjectDeletes } from "@saa/storage";
import { Context, type RuntimeTransaction } from "./shared/context.js";
import { conflict, allow } from "./shared/records.js";
import { requireIdle } from "./execution/index.js";

// Event expiry affects only the stream. Purging a closed session must clean
// both domains, including execution receipts and out-of-line objects.
export async function retention(
  tx: RuntimeTransaction,
  p: Principal,
  op: "expire" | "purge",
  d: Data,
) {
  allow(p.kind === "admin");
  if (
    op === "purge" &&
    (await tx.one(
      "SELECT 1 FROM saa_tombstones WHERE tenant=? AND sid=?",
      p.tenant,
      id(d.sessionId),
    ))
  )
    return { deleted: true };
  const c = await Context.open(tx, p, id(d.sessionId));
  if (op === "purge") {
    conflict(c.session.closed, "close session before deleting");
    await requireIdle(c);
    conflict(
      !(await tx.one(
        "SELECT 1 FROM saa_calls WHERE tenant=? AND sid=? AND status NOT IN ('succeeded','failed','canceled')",
        ...c.sk,
      )),
      "unresolved tool",
    );
    await tx.exec(
      "INSERT INTO saa_tombstones(tenant,sid,removed) VALUES(?,?,?)",
      ...c.sk,
      tx.now,
    );
    await queueObjectDeletes(tx, ...c.sk);
    for (const table of [
      "deadlines",
      "outbox",
      "artifacts",
      "events",
      "messages",
      "checkpoints",
      "steps",
      "consumers",
      "wakeups",
      "jobs",
      "observable",
      "turn_routes",
      "requirements",
      "metering",
      "attempts",
      "operations",
      "receipts",
      "calls",
      "turns",
      "threads",
      "members",
      "sessions",
    ])
      await tx.exec(
        "DELETE FROM saa_" + table + " WHERE tenant=? AND sid=?",
        ...c.sk,
      );
    return { deleted: true };
  }

  const seq = integer(d.before, c.floor, c.seq);
  await tx.exec(
    "UPDATE saa_sessions SET floor_seq=? WHERE tenant=? AND sid=?",
    seq,
    ...c.sk,
  );
  await tx.exec(
    "DELETE FROM saa_events WHERE tenant=? AND sid=? AND seq<=?",
    ...c.sk,
    seq,
  );
  return { floor: seq };
}
