---
title: "Continue a task from another client"
description: "Look up a CLI request, open it in a browser or editor and verify the same task and progress."
---

# Continue a task from another client

CLI, Web Chat, editors and SDKs can follow one conversation on the same service. Choose one starting point and keep the session and request IDs.

## 1. Pick a service

| Environment | Start here | Original request ID |
| --- | --- | --- |
| Local App Server | Complete step 2 of the [quickstart](../quick-start.md) and leave the task awaiting approval | `demo-1` |
| Cloud Agents | Follow the CLI steps for a [hosted session](../cloud/quick-start.md), then press Ctrl+C to stop watching | `task-001` |

Use a [signed-in CLI](cli.md). Set `SESSION_ID` and `REQUEST_ID` to the values from your request. In another terminal, use the same endpoint, identity, space and client configuration directory.

```bash
agentrt --session "$SESSION_ID" receipt "$REQUEST_ID"
agentrt --session "$SESSION_ID" status
agentrt --session "$SESSION_ID" watch
```

## 2. Continue in the browser

Open [Web Chat on the same service](web-chat.md). Use the original user token locally, or open the conversation from the cloud workspace. Match the session and task. If approval is pending, check the tool name, arguments and environment before deciding. For a completed task, inspect the result directly.

## 3. Verify in the terminal

Stop `watch` and retrieve the receipt again. Expect the same task ID with updated progress. Use `session/load` in an [ACP editor](acp.md) or `open` in a [client SDK](reference.md) to return to the conversation.

Reading progress requires no new submission. Use `steer` to adjust the active task. Submit a new request ID to queue another question. [Invite a collaborator](collaboration.md) to give another person access.
