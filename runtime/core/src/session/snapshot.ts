import { executionView } from "../execution/index.js";
import { type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { type Thread } from "../shared/records.js";
import { cursor } from "../shared/cursors.js";
import { artifactList } from "../shared/artifacts.js";

export async function snapshot(
  c: Context,
  info: Data,
  write: boolean,
  approve: boolean,
  scope?: string,
  includeMessages = false,
) {
  const { tx, sk, sid, actor: p } = c;
  const filter = scope ? " AND tid=?" : "";
  const args = scope ? [...sk, scope] : sk;
  const threads = (
    await tx.rows(
      "SELECT payload FROM agentrt_threads WHERE tenant=? AND sid=?" + filter,
      ...args,
    )
  ).map((row) => {
    const th: Thread = JSON.parse(row.payload);
    return {
      threadId: th.threadId,
      definitionVersion: th.definition.version,
      agentId: th.definition.id,
      parent: th.parent,
      closed: th.closed,
    };
  });
  const publicStates = await tx.rows(
    "SELECT tid,payload FROM agentrt_observable WHERE tenant=? AND sid=?" + filter,
    ...args,
  );
  const state = new Map(
    publicStates.map((row) => [row.tid, JSON.parse(row.payload)]),
  );
  return {
    ...info,
    ...(includeMessages
      ? {
          messages: (
            await tx.rows(
              "SELECT payload FROM agentrt_messages WHERE tenant=? AND sid=?" +
                filter +
                " ORDER BY seq",
              ...args,
            )
          ).map((row) => JSON.parse(row.payload)),
        }
      : {}),
    artifacts: await artifactList(c, scope),
    threads: threads.map((th) => ({
      ...th,
      observable: state.get(th.threadId) ?? { version: 0, value: {} },
    })),
    ...(await executionView(c, write, approve, scope, includeMessages)),
    sequence: String(c.seq),
    cursor: cursor(p.tenant, sid, c.seq, scope),
  };
}
