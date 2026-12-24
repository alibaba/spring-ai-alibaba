---
title: "Streaming and reconnecting"
description: "Build a view from a snapshot, separate previews from committed events and save reading positions safely."
---

# Streaming and reconnecting

A user can start work in a terminal and join from a browser. The second client reads the current state and then consumes changes. Neither client has to relay messages to the other.

![Clients resume independently across replicas](/img/docs-3.0/subscriptions.svg)

The examples below cover client behavior. See [subscriptions across replicas](../runtime/subscriptions.md) for read coalescing, preview delivery and backpressure.

## First connection

Call `watch` on the `session` from the [TypeScript example](typescript.md). The handlers below stand for the application’s rendering and storage functions.

```ts
const controller = new AbortController();
for await (const change of session.watch({
  fromSnapshot: true, preview: true, signal: controller.signal,
})) {
  if (change.type === "snapshot") {
    await replaceViewAndCursor(change.snapshot, change.snapshot.cursor);
  } else if (change.type === "committed") {
    await applyEventAndCursor(change.event, change.event.cursor);
  } else {
    displayPreview(change.preview);
  }
}
```

| Update | Handling | Advance cursor |
| --- | --- | --- |
| `snapshot` | Replace the view and clear stale previews | Use the supplied cursor |
| `committed` | Apply in order and deduplicate by sequence | After applying successfully |
| `preview` | Show partial text or live tool output | No, it may never replay |

## Reconnect

When the complete view is cached, use `session.watch({ cursor, signal })`. Partition caches by service, space, identity and session. Pass the opaque server cursor back unchanged. Store `event.seq` as a string to avoid precision loss.

Request a fresh snapshot if only a cursor remains, the cache is corrupt or the service requires a reset. Commit state and cursor together to avoid skipping an event after a crash. Call `controller.abort()` on page exit to close the subscription. To stop the task itself, call [cancel](reference.md) separately.

## Opening a long session

To show recent work first, add `windowSize: 40, includeMessages: true` to the `watch` options above. You can also load a snapshot and fetch earlier messages on demand.

```ts
const view = await session.snapshot(controller.signal, true, 40);
if (view.historyCursor) {
  const older = await session.history({
    direction: "backward", cursor: view.historyCursor, limit: 60,
  });
  prependMessages(older.items.slice().reverse());
}
```

Set `windowSize` from 1 to 250. The snapshot includes the most recent turns plus older unfinished turns, keeping pending approvals visible. When messages are requested, Runtime also reads up to twice the window size in recent messages. Omit the window for a full snapshot.

**Events and history have separate cursors.** Subscribe from `view.cursor` for changes after the snapshot. Page backward from `view.historyCursor` to read earlier messages. Each page is newest first. Continue with `older.cursor` until it is empty. Browsing history leaves the live subscription position unchanged.

## Multiple clients and slow connections

Each device saves its own processed position. The SDK can reconnect to another replica of the same service. The server uses `Last-Event-ID` first and falls back to the `cursor` query parameter. When a cursor expires, the SDK reloads a snapshot with the same window and follows events from there. The snapshot recovers current state. Events removed by retention can no longer be replayed individually.

During congestion, live previews may be dropped. Runtime pauses the next page read for a blocked connection and closes it after 15 seconds of continuous write backpressure. Other clients and running tasks continue. Process each update before requesting the next one to bound client memory.

## Let the SDK save the subscription position

Use `follow` in a long-running Node.js client. Assign each independent view a stable subscriber name and reuse it on reconnect. This example uses the same `session` and your application's rendering functions.

```ts
import { sessionBookmarks } from "@agentrt/agent-sdk/node";

const controller = new AbortController();
await session.follow(
  "desktop",
  sessionBookmarks,
  async update => {
    if (update.type === "preview") {
      displayPreview(update.preview);
      return;
    }
    await persistView(update);
  },
  { signal: controller.signal, preview: true },
);
```

The SDK saves the cursor for a snapshot or committed event only after your callback succeeds. Wait for durable storage in `persistView`. A crash between persisting the view and saving the cursor can replay the last event. Deduplicate by sequence number. Previews never advance the cursor.

In the CLI, `reference` prints the session location and `follow` resumes a named subscription.

```bash
agentrt --session "$SESSION_ID" reference
agentrt --session "$SESSION_ID" follow desktop
```

Bookmarks are scoped by service, credentials, space, session, thread and subscriber name. New credentials start from a snapshot. Browser clients can implement their own `load(scope)` and `save(bookmark)` store.
