---
title: "Sessions and Turns"
description: "Understand sessions, threads, Turns and attempts, and decide when to queue, steer or cancel."
---

# Sessions and Turns

A **Session** is a collaboration space you can reopen. It links messages, members, pending approvals and execution history. Close a tab or terminal, then return using the same identity and session ID.

## How input becomes work

| Object | Identifier | When it changes |
| --- | --- | --- |
| Session | `sessionId` | Assigned on creation and reused on reconnect |
| Thread | `threadId` | Starts on `main`. Branches can keep separate context |
| Logical task | `turnId` | A new question normally creates a Turn. Takeover preserves it |
| Submission key | `requestId` | Chosen by the caller and reused for the same submission |
| Execution attempt | `runId`, `attemptId` | The kernel tracks attempts and step retries. A platform API's `runId` identifies a logical task |

Different sessions can run concurrently up to worker capacity. A thread normally answers in order so two Turns do not mutate the same context concurrently. Subtasks can work on their own threads while the parent collects results. Members of one session can have different permissions.

## Queue, steer or cancel

- Use `send` for a question that needs a separate answer. It can queue behind active work.
- Use `steer` to redirect active work. The harness reads the instruction at its next input boundary. A dispatched tool may still finish.
- Use `cancel` to stop future work. Confirm the final status and check operations already in flight.

## Observe progress

Read a snapshot and follow the [event stream](../sdk/events.md) from its cursor. For a `waiting` Turn, identify the wait first. Approvals need an authorized participant, external tools need a result and timers need time to pass. Submitting the question again can create extra work.

## Open a long session

Use `windowSize` to limit the number of recent Turns on the first screen. Older unfinished work remains visible. Keep `historyCursor` for older messages, `cursor` for new events and `requestId` for retrieving a submission receipt. See [view recovery](subscriptions.md).
