---
title: "Session events and persistence"
description: "Understand the guarantees of receipts, snapshots, committed events and live previews."
---

# Session events and persistence

Each client can leave and return independently. The server retains task progress while each client tracks its own reading position. At acceptance, Runtime stores the Turn, request receipt and corresponding events together. A caller can look up the receipt by request ID even if the response was lost.

![Event storage and subscriptions across replicas](/img/docs-3.0/subscriptions.svg)

Clients can read the same history at different positions. Learn how [subscriptions across replicas](subscriptions.md) coalesce reads and isolate slow connections, or [subscribe with the SDK](../sdk/events.md).

## Four views of progress

| Record | Question it answers | After a disconnect |
| --- | --- | --- |
| Receipt | Which task did this submission create? | Retrieve by session and request ID. Inference may still be queued |
| Snapshot | Which messages, tasks and pending items exist now? | Load the view with the cursor it includes |
| Committed event | What changed since the last read? | Resume from the saved cursor and deduplicate by sequence |
| Live preview | What is the model generating now? | Display temporarily. It may be lost. Reconcile with the committed output |

## Close the gap between snapshot and subscription

A snapshot includes a cursor for that view. Start the subscription there. If the task finishes while the connection is being established, the client can still read the subsequent commit. Fetching the latest position separately after the snapshot could skip changes between those reads.

Each view saves its own progress. Apply an event before recording the new position. Read a fresh snapshot if the cursor expires, the identity changes or the cache becomes invalid. See [subscribe and reconnect](../sdk/events.md) for client code.

## What can an event stream restore?

Events reconstruct the visible view. A replacement worker also needs [execution checkpoints](recovery.md) with model inputs, tool calls, wait conditions and private application state. A preview cannot confirm that an external action ran. Submit a separate [control operation](protocol.md) to change the task.
