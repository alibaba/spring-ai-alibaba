---
title: "Subtasks, triggers and inbox"
description: "Delegate to subagents, choose between waiting and background updates, configure triggers and manage work across sessions."
---

# Subtasks, triggers and inbox

A primary agent can delegate independent questions to different roles and decide based on their results. The platform records parentage, progress and decisions for each subtask. The task tree shows which branch is waiting for someone.

## Define and use roles

Prepare `review.md` for a personal agent’s workspace. List allowed tools explicitly. `tools: []` disables business tools. Workspaces are isolated by default.

```markdown
---
description: Check whether the evidence meets the acceptance criteria
tools: [request_review]
workspace:
  mode: isolated
---
List missing evidence. Ask for a decision when necessary.
```

```bash
agentrt subagent put review ./review.md
agentrt subagent list
agentrt workspace apply
agentrt new "Acceptance checks"
agentrt send "Ask review to inspect the acceptance criteria."
agentrt tasks
```

Register additional roles the same way. Parallel calls depend on the primary agent’s instructions and a model that supports multiple tool calls. Team sessions use [published team roles](collaboration.md).

| Method | Parent and result | Cancellation |
| --- | --- | --- |
| Role tools such as `agent__review` | Children run separately. The same Turn collects their results, including branch failures | Parent cancellation propagates to linked running tasks |
| `start_job` | Returns a job ID. The conversation stays available. Completion queues a new reporting Turn | Cancel the background job separately |

## Trigger work

Choose a trigger in the target session. Each creation below sets up a real source of work. Disable each when finished.

```bash
agentrt trigger once "$ISO_TIME" "Prepare a summary"
agentrt trigger interval 3600 "Check for changes"
agentrt trigger event "Review the incoming update"
agentrt trigger list
agentrt trigger fire "$TRIGGER_ID" "$EVENT_ID" "Updated requirements"
agentrt trigger disable "$TRIGGER_ID" --yes
```

Use an ISO timestamp with timezone for one-time actions. Intervals are in seconds and missed intervals coalesce into one catch-up. Use `fire` with event triggers and retry with the same source event ID and input. Disabling a trigger leaves accepted work to be handled separately.

## Work across conversations

The platform links pending subtask approvals to the root session. Use the [inbox](../sdk/inbox.md) to find a branch, review it and return to the task tree. Check [channel delivery](channels.md) for external notification receipts.
