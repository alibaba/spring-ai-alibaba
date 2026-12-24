---
title: "Interruption and recovery"
description: "Distinguish committed results, retryable steps and external outcomes that need verification."
---

# Interruption and recovery

Recovery starts with the durable record of the original Turn. A compatible worker rebuilds context and reuses confirmed results. Uncommitted variables, partial output and open file handles do not move with the task.

When only the client disconnected, retrieve the original receipt by request ID and resume from the [session cursor](subscriptions.md). A replacement Worker takes over interrupted execution once the original lease is no longer valid.

## Locate the interruption

| Interruption | Recovery |
| --- | --- |
| Submission response lost | Look up the original `requestId`. Keep the same session, key and payload on retry |
| Client disconnected | The service continues. Resume from a cursor or a fresh snapshot |
| Model streaming | Uncommitted output is a preview. Retry the saved input within budget. Both attempts may incur charges |
| Decision committed | Reuse the decision and tool call IDs to avoid planning an accepted action again |
| Worker exits during approval | Preserve the interaction ID and wait. Resume the same Turn after an authorized decision |
| Remote job in progress | Query the original execution or await its callback without launching another job |
| Tool may have acted but receipt is missing | Check the business key first. Retry only when safely idempotent. Keep unresolved work pending |
| Some parallel calls finished | Keep recorded results and resolve missing calls individually. Match each result to its call |
| Result stored before the next model call | The adapter reconstructs native messages and adds missing results before continuing |

## Resolve an uncertain write

Keep a mapping from `executionId` to the downstream request key. Retrieve the result if the external service confirms completion. Retry only when the action is known to be safe. If the service supports neither lookup nor deduplication, reconcile manually. A timeout alone cannot establish whether a write occurred.

## Automatic takeover and manual rollback

Takeover preserves progress. A manual restore changes the starting point for future work. With a direct App Server connection, inspect checkpoints and try a branch first.

```bash
agentrt checkpoints
agentrt fork alternative "$POSITION"
agentrt --thread alternative send "Review this conclusion"
```

A restore requires the target and the expected current head to protect newer work. Restoring history does not reverse external effects. See the [command reference](../sdk/reference.md) for cloud arguments.
