---
title: "Inbox and notifications"
description: "Find work across sessions, trace a subtask to its source and distinguish approval, read and delivery receipts."
---

# Inbox and notifications

Work in Cloud Agents may span several parallel subagents. The inbox collects decisions that need your attention across conversations.

## Find the original task

```bash
agentrt recent --unread --limit 20
agentrt inbox --pending --limit 20
agentrt inbox watch
```

Use `recent` to find sessions with updates and `inbox` for actionable items. Use `agentrt inbox business` for business tasks. Pass the next page cursor to `--after` with the same filters. Session lists, inbox pages and event streams each have separate cursors.

## Act on the waiting branch

Read the session and root task IDs from the item. Inspect the tree with the first command. Before running the second, confirm that the subtask is waiting, review the call and environment, and check your permissions.

```bash
agentrt --session "$SESSION_ID" tasks "$ROOT_TURN"
agentrt --session "$SESSION_ID" task approve "$TASK_ID" "$INTERACTION_ID"
```

Approval advances that branch. When the parent sees a result depends on whether it [waits for subtasks or receives a background report](../cloud/tasks.md). Marking a notification read only changes the reminder.

## Receive results elsewhere

[Bind your channel identity](../cloud/channels.md) for DingTalk or Feishu direct messages. Notifications may contain only a task identifier and status. Opening details still requires authorization. If the session already shows a result but no notification arrived, check delivery receipts before submitting the question again.
