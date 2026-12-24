---
title: "Managed execution and CLI delegation"
description: "Launch a harness with App Server or delegate from your existing terminal. Learn which work each path can recover."
---

# Managed execution and CLI delegation

Choose **managed execution** when a replacement process must pick up a tool decision made before an interruption. Choose **task delegation** to send a self-contained task from the assistant you already use.

| Aspect | Managed execution | Task delegation |
| --- | --- | --- |
| Who runs the loop | App Server starts a worker that loads Pi or launches Codex | You start the outer assistant. The target service has its own worker |
| What Runtime sees | Committed model steps, tool calls, approvals and results | Explicitly delegated tasks and follow-ups |
| Where to resume | Reopen the original session and Turn | Retrieve the delegated task from the assistant or terminal |

Build the source using the [quickstart](../quick-start.md). Run `export PATH="$PWD/bin:$PATH"` in the repository root or the unpacked distribution, then check that `agentrt --help` works.

## Let App Server run the agent

### Pi

[Embed Pi in App Server](pi.md) and rebuild context from committed messages and tool results.

### Codex

[Run the local Codex CLI](codex.md) and resume steps on its saved native thread.

### Submit and retrieve a task

In a second terminal, run `export PATH="$PWD/bin:$PATH"` in the same directory. [Log in locally](../sdk/cli.md) and submit a request.

```bash
agentrt --agent default new "Project review"
agentrt --agent default send "List the top-level files" --request files-1
agentrt --agent default receipt files-1
agentrt --agent default status
```

After restarting, use the same data directory, workspace and harness. Retrieve the original Turn with the session ID and `receipt files-1`. Respond to any outstanding approval in that session. In production your deployment system can start [external workers](deployment.md).

## Delegate from an existing assistant

Check `agentrt --help` for `install` and `delegated`. If your build lacks these commands, use managed execution above.

Start with a reachable Runtime and a user token authorized for the target agent. Store **only that user token** in the private file named by `TOKEN_FILE`. Set permissions to `600` on Unix. Keep `local.env` private because it also contains administrative and worker credentials.

```bash
agentrt doctor --entry delegate --harness pi --token-file "$TOKEN_FILE"
agentrt install pi --token-file "$TOKEN_FILE" --agent default
```

For Codex, replace both occurrences of `pi` with `codex`. Pass `--url` for a different Runtime endpoint. Reopen the assistant to load the Pi extension or the Codex MCP server. Use `agentrt_start` to submit a task, `agentrt_status` to inspect it, `agentrt_follow_up` to continue and `agentrt_cancel` to cancel.

The target service keeps processing accepted tasks after the assistant closes. Use `/agentrt-tasks` in Pi or list tasks from the terminal and retrieve one by session ID.

```bash
agentrt delegated --token-file "$TOKEN_FILE"
agentrt delegated "$SESSION_ID" --token-file "$TOKEN_FILE"
```

To run business methods in a JVM, see [Java Hands](tools.md). To carry selected history to a different service, [review the context](../sdk/personal.md) first.
