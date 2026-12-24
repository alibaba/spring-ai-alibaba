---
title: "Streaming and reconnecting"
description: "Build a view from a snapshot, separate previews from committed events and save reading positions safely."
---

# Streaming and reconnecting

A user can start work in a terminal and join from a browser. The second client reads the current state and then consumes changes. Neither client has to relay messages to the other.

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
