import { restoreObservable } from "../shared/observable.js";
import { type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { conflict, allow } from "../shared/records.js";
import { forkState, requireIdle } from "../execution/index.js";

export async function threadCommand(
  c: Context,
  op: string,
  d: Data,
  tid: string,
  scope: string | undefined,
  write: boolean,
) {
  const { role, sid } = c;
  if (op === "close") {
    allow(role === "owner");
    await requireIdle(c, scope);
    if (scope) {
      const thread = await c.thread(tid);
      if (!thread.closed) {
        thread.closed = true;
        await c.saveThread(thread);
        await c.event("thread.closed", {}, undefined, tid);
      }
    } else if (!c.session.closed) {
      c.session.closed = true;
      await c.event("session.closed");
    }
    return { closed: true };
  }

  allow(write);
  return c.once("threads", d.requestId, { ...d, op }, async () => {
    conflict(!c.session.closed);
    const original = await c.thread(d.sourceThreadId ?? "main");
    const { checkpoint, appState, publicState } =
      op === "fork"
        ? await forkState(c, original, d.position)
        : { checkpoint: {}, appState: {}, publicState: undefined };
    await c.saveThread(
      {
        threadId: tid,
        definition: original.definition,
        checkpoint,
        appState,
        closed: false,
        epoch: 0,
      },
      true,
    );
    await c.event(
      "thread.opened",
      { source: original.threadId, fork: op === "fork" },
      undefined,
      tid,
    );
    if (publicState?.version) await restoreObservable(c, tid, publicState);
    return { threadId: tid, sessionId: sid };
  });
}
