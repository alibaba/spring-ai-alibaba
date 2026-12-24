---
title: "Agent Runtime CLI"
description: "Configure endpoints, select sessions, submit tasks, handle approvals and follow progress."
---

# Agent Runtime CLI

The Agent Runtime CLI (`agentrt`) shares connection settings with `agentrt-acp`. Run these commands from the repository root after [building from source](../quick-start.md), or from the root of the unpacked distribution.

```bash
export PATH="$PWD/bin:$PATH"
agentrt connect local --url http://127.0.0.1:8100
sed -n 's/^AGENTRT_TOKEN=//p' .agentrt/local.env | agentrt login
agentrt --help
```

To switch to a hosted endpoint, run `agentrt connect cloud --url "$GATEWAY"` and [sign in](../cloud/quick-start.md). `agentrt --mode local list` selects a service for one invocation. In `agentrt server --mode embedded`, `--mode` selects the [Worker mode](../runtime/app-server.md).

## Choose the right command

| Command | Effect |
| --- | --- |
| `agentrt server --harness pi` | Start a local service and worker. Use `serve` for a simulated model |
| `agentrt install pi` or `agentrt install codex` | [Install a delegation integration](../runtime/pi-codex.md). Also supply `--token-file` |
| `agentrt connect local` or `agentrt connect cloud` | Select the client's default connection. Existing sessions stay on their original service |
| `agentrt placement` | Inspect the selected session's execution locations. Preview and confirm changes for future Turns |

## Target a session

```bash
agentrt list
agentrt open "$SESSION_ID"
agentrt --session "$SESSION_ID" send "Summarize the changes" --request summary-1
agentrt --session "$SESSION_ID" receipt summary-1
agentrt --session "$SESSION_ID" status
agentrt --session "$SESSION_ID" watch
```

For interactive use the CLI remembers a session in the current directory. Check `status` after changing directories, services or agents. Scripts should pass `--session` and `--json` explicitly. `send -f` follows the submitted task. `watch` follows the session. Press Ctrl+C to stop watching and return later.

Use `--window` to limit the recent turns loaded from a long session. `status` reads the current view and `watch` continues streaming. Both retain unfinished turns outside the window. Choose a size from 1 to 250 or omit it for a full snapshot.

```bash
agentrt --session "$SESSION_ID" status --window 40
agentrt --session "$SESSION_ID" watch --window 40
```

For a long session, use `agentrt --session "$SESSION_ID" status --window 40` to inspect recent Turns and older unfinished work. Use `receipt` with the original request ID to check acceptance. See [resuming after a disconnect](events.md).

## Change work in progress

| Intent | In the selected session |
| --- | --- |
| Add a constraint | `agentrt steer "$TURN_ID" "Include tests"` |
| Approve or decline | `agentrt approve "$TURN_ID" "$INTERACTION_ID"` or substitute `deny` |
| Request cancellation | `agentrt cancel "$TURN_ID"` |
| Resume reading | `agentrt watch --cursor "$CURSOR"` |

## Configuration and credentials

`AGENTRT_HOME` defaults to `~/.agentrt`. `connect` stores the selected connection there. `AGENTRT_MODE` and `AGENTRT_URL` can override saved settings. Use `AGENTRT_TOKEN` or `AGENTRT_TOKEN_FILE` for non-interactive authentication. Separate profiles with `AGENTRT_HOME` and clear stale overrides when switching environments. Keep tokens out of arguments, commits and shared logs.

## Work across clients

Open the same service and session to change clients. Use `placement` for [personal devices](../cloud/devices.md) and `agentrt transfer` to [review and copy context to another service](personal.md).
