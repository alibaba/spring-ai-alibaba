import { history } from "./history.js";
import { executionView } from "../execution/index.js";
import { type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { cursor } from "../shared/cursors.js";
import { artifactList } from "../shared/artifacts.js";

export async function snapshot(
  c: Context,
  info: Data,
  write: boolean,
  approve: boolean,
  scope?: string,
  includeMessages = false,
  windowSize?: number,
) {
  const { tx, sk, sid, actor: p } = c;
  const filter = scope ? " AND tid=?" : "";
  const args = scope ? [...sk, scope] : sk;
  // Avoid transferring or decoding an entire private Harness checkpoint just
  // to render the thread list on reconnect.
  const metadata = tx.pg
    ? `SELECT tid, doc->'definition'->>'version' AS version, doc->'definition'->>'id' AS agent,
      (doc->'parent')::text AS parent,doc->>'closed' AS closed
     FROM (SELECT tid,payload::json AS doc FROM agentrt_threads WHERE tenant=? AND sid=?${filter}) AS threads`
    : `SELECT tid,json_extract(payload,'$.definition.version') AS version,json_extract(payload,'$.definition.id') AS agent,
      json_extract(payload,'$.parent') AS parent,json_extract(payload,'$.closed') AS closed
     FROM agentrt_threads WHERE tenant=? AND sid=?${filter}`;
  const threads = (await tx.rows(metadata, ...args)).map((row) => ({
    threadId: row.tid,
    definitionVersion: row.version,
    agentId: row.agent,
    parent: row.parent ? JSON.parse(row.parent) : undefined,
    closed: row.closed === 1 || row.closed === "true",
  }));
  const publicStates = await tx.rows(
    "SELECT tid,payload FROM agentrt_observable WHERE tenant=? AND sid=?" +
      filter,
    ...args,
  );
  const state = new Map(
    publicStates.map((row) => [row.tid, JSON.parse(row.payload)]),
  );
  const recent =
    windowSize && includeMessages
      ? await history(
          c,
          { direction: "backward", limit: windowSize * 2 },
          scope,
        )
      : undefined;
  return {
    ...info,
    ...(windowSize ? { windowSize, historyCursor: recent?.cursor } : {}),
    ...(includeMessages
      ? {
          messages: recent
            ? recent.items.reverse()
            : (
                await tx.rows(
                  "SELECT payload FROM agentrt_messages WHERE tenant=? AND sid=?" +
                    filter +
                    " ORDER BY seq",
                  ...args,
                )
              ).map((row) => JSON.parse(row.payload)),
        }
      : {}),
    artifacts: await artifactList(c, scope, windowSize),
    threads: threads.map((th) => ({
      ...th,
      observable: state.get(th.threadId) ?? { version: 0, value: {} },
    })),
    ...(await executionView(
      c,
      write,
      approve,
      scope,
      includeMessages,
      windowSize,
    )),
    sequence: String(c.seq),
    cursor: cursor(p.tenant, sid, c.seq, scope),
  };
}
