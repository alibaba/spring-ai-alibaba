---
title: "Session API reference"
description: "Look up TypeScript, Java and CLI operations and distinguish local and platform features."
---

# Session API reference

## Choose an SDK

| Task | TypeScript package | Java Maven coordinates |
| --- | --- | --- |
| Create sessions, submit tasks and track progress | [`@agentrt/agent-sdk`](typescript.md) | [`com.alibaba.agentrt:agent-sdk`](java.md) |
| Build a [harness adapter](../runtime/adapter.md) | `@agentrt/adapter-sdk` | `com.alibaba.agentrt:adapter-sdk` |
| [Run tools](../runtime/tools.md) in a separate environment | `@agentrt/hands-sdk` | `com.alibaba.agentrt:hands-sdk` |
| Integrate directly with the [Runtime protocol](../runtime/protocol.md) | `@agentrt/runtime-sdk` | `com.alibaba.agentrt:runtime-sdk` |

Applications only need the session SDK to access both App Server and Cloud Agents.

## Session operations

In this table `client` refers to TypeScript’s `AgentClient` or Java’s `AgentConnection`. Other methods operate on an open session. `req` identifies one logical request, `turn` is the accepted task ID and `item` identifies a pending decision.

| Action | TypeScript | Java | CLI |
| --- | --- | --- | --- |
| Create | `client.createSession({ agentId, title })` | `client.createSession(agentId, title)` | `new` |
| Open | `client.open(id)` | `client.open(id)` | `open` |
| Submit | `submit(input, { requestId: req })` | `submit(req, input)` | `send --request` |
| Receipt | `receipt(req)` | `findTurn(req)` | `receipt` |
| State | `snapshot()` | `snapshot()` | `status` |
| Progress | `watch({ cursor })` | `events(cursor, limit)` | `watch --cursor` |
| Steer | `steer(turn, text)` | `steer(req, turn, text)` | `steer` |
| Approve | `approve(turn, item, true)` | `approve(req, turn, item, true)` | `approve` |
| Cancel | `cancel(turn)` | `cancel(req, turn)` | `cancel` |

[Resuming subscriptions](events.md) shows how to save a view and cursor together. In TypeScript, call `watch({ fromSnapshot: true, windowSize: 40, includeMessages: true })` for recent activity. In the CLI, use `agentrt status --window 40`.

## Choosing extensions

Local TypeScript clients can specify `threadId` to address a thread. The shared cloud interface accepts only `main`. Use the [task APIs](../cloud/tasks.md) for managed subtasks. Team sessions and device binding require Cloud Agents.

The shared `editor` role maps to the platform’s `contributor`. The TypeScript facade maps a native cloud receipt’s `runId` to `turnId`. Keep the platform fields when calling the [Cloud API](../cloud/api.md) directly.

## Locate sessions and transfer context

| Goal | TypeScript session API | CLI |
| --- | --- | --- |
| Locate the original session | `reference()` | `reference` |
| Persist a subscription position | `follow(name, store, receive)` | `follow NAME` |
| Inspect eligible devices and blockers | `placement()` | `placement` |
| Assign a tool to a paired device for future Turns | `configurePlacement(view, patch, requestId)` | Preview `placement tool NAME DEVICE_ID` and confirm |
| Carry completed work to another service | `exportContext(options)`, then `importSession` on the target client | `transfer export`, `transfer inspect`, `transfer import` |

Device configuration requires an eligible private cloud session. Submit with `expectedPlacementRevision` to guard against stale locations. If the version changes, refresh the configuration and confirm again. See [execution locations](../cloud/devices.md) and [context transfer](personal.md).
