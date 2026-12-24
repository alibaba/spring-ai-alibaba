---
title: "Hosted sessions and execution grants"
description: "Understand session bindings, user access, execution grants and control plane outages."
---

# Hosted sessions and execution grants

When a client opens a session through Gateway, Agent Service checks the caller’s identity and space, then resolves the agent, version and environment. Runtime stores the session and task progress. Clients return through the same Gateway while Pi workers advance tasks under execution grants.

## What stays bound?

- **Definition and workspace** retain the release selected at creation. Verify new skills and instructions in a new session. Committed model inputs and tool outcomes remain available during recovery.
- **Member and resource permissions** can change. Current access determines whether a caller can read, steer or approve. External operations also require valid execution grants.
- **Placement** can change in an eligible idle private session. Changes apply to subsequent Turns. See [devices and placement](devices.md).

## Listing sessions and restoring on demand

Use `GET /v1/sessions?summary=true&limit=100` to list visible session summaries. Agent Service skips loading a Runtime snapshot for every row. Pass `nextCursor` as `after` for the following page. Always check this cursor because permission filtering can return fewer than 100 items.

Open a session with `GET /v1/sessions/{id}?windowSize=40` for recent work, unfinished turns and authorized approval details. Subscribe to `GET /v1/sessions/{id}/events/stream` with the snapshot's `cursor`. Current access permissions apply on each read. The SDK handles reconnection and expired cursors as described in [Streaming and reconnecting](../sdk/events.md).

## What happens during an interruption?

| Condition | Behavior |
| --- | --- |
| A client closes or a user signs out | Accepted tasks can continue under valid execution grants. Sign back in to inspect the session |
| The service cannot verify user access | The user operation is denied or temporarily unavailable. Check identity and space before retrying |
| A grant expires or a step requires a control plane resource | The step can resume when the grant or resource becomes available. Explicit revocation stops further dispatch |
| An external write is in flight | Reconcile its outcome. Revocation and cancellation cannot undo completed effects |

Control Plane propagates version and permission changes through RocketMQ. Valid grants and locally available resources can sustain work during an outage. First access to a resource that has yet to synchronize may need to wait. Use the [session API](api.md) to retrieve a lost receipt. See [operations](deployment.md) to diagnose platform availability.
