---
title: "Editor integration with ACP"
description: "Configure a stdio entry point, load sessions, send prompts and handle permission requests in an editor."
---

# Editor integration with ACP

The Agent Client Protocol (ACP) adapter is a local process between the editor and Agent SDK. The editor sends JSON-RPC over stdio. The adapter uses the CLI profile to reach App Server or Cloud Agents. Work already submitted remains accessible from other clients after closing the editor.

## Configure the process

[Sign in with the CLI](cli.md) and check `agentrt list`. Enter these launch settings in an ACP-compatible editor. The enclosing settings format varies by editor. Replace the paths and ensure Node.js is on the editor’s path.

```json
{
  "command": "/absolute/path/to/agent-runtime/bin/agentrt-acp",
  "env": {
    "AGENTRT_HOME": "/absolute/path/to/client-profile",
    "AGENTRT_AGENT": "review"
  }
}
```

Point `AGENTRT_HOME` at the authenticated profile. `review` is a local demo agent. In cloud mode set `AGENTRT_AGENT` to a hosted agent ID or omit it to resolve your personal agent. To use a local directory, [pair a device](../cloud/devices.md) and set `AGENTRT_DEVICE` before creating a hosted session.

## Verify the integration

- Negotiate protocol version 1 during initialization. Use `session/list` to find a conversation, then `session/load` to reopen it. Use `session/new` for a separate conversation.
- `session/prompt` submits text. `session/update` carries incremental output. `session/request_permission` asks the user for a decision. Send `session/cancel` only to explicitly stop work.
- Inspect the same session ID in the CLI. If lists differ, compare the account, space, `AGENTRT_HOME` and inherited environment variables. Loading a session does not upload the editor directory.

## Work with an existing task in the editor

In editors that support slash commands, replace the placeholders below with actual IDs.

```text
/status
/watch TURN_ID
/steer TURN_ID Include tests
/cancel-turn TURN_ID
```

Choose the action you need. `/watch` follows the task and `/steer` adds instructions. Use `/cancel-turn` only to stop it.

In an eligible private session, use `/placement` to inspect current locations. Preview cloud reasoning and a device read with `/placement harness=cloud read_file=DEVICE_ID`. Check the destination and model endpoint, then use the returned `/confirm-placement` command within one minute. Preview again if it expires or the target changes.
