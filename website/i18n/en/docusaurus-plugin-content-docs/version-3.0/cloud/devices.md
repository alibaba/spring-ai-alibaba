---
title: "Personal devices and execution placement"
description: "Choose model and file execution locations independently and review grants, versions, approvals and device availability."
---

# Personal devices and execution placement

Choose **inference and tool locations independently** for a personal session. Pi can reason in the cloud while a single file tool runs on your computer. Alternatively, run compatible Pi model steps on your device and leave authorized tools in the cloud. The cloud retains the session, versions, decisions and execution progress shared across CLI and Web Chat.

A `placement` change applies to future Turns in that session. To carry selected history into another App Server, Codex or Spring AI, [review and import context](../sdk/personal.md).

> Before running inference on a device, check that both your platform and device support Pi placement. Inspect `agentrt --help` and `agentrt placement` for options available to the current session.

## Choose the model step and tool location separately

| Pi model step | File tool | Behavior |
| --- | --- | --- |
| Cloud | Cloud | All clients may disconnect while the hosted environment continues |
| Cloud | Device | Reasoning stays in the cloud. The selected tool reads the paired directory and waits if the device is offline |
| Device | Cloud | The device calls its configured model service. Tools run in the authorized cloud environment with platform credentials |
| Device | Device | Both steps need the device online. The cloud still records the session and enforces tool policy |

The device is the computer running the device process. A phone viewing the session does not have to run inference. Cloud Agents prepares context, compacts history and commits results. The device may call a remote model service. Use [local App Server](../runtime/app-server.md) if you want the session database on your own machine.

## 1. Pair a directory and advertise capabilities

[Sign in to Gateway](quick-start.md) with your personal account. Select a private root session you own in your personal namespace. Shared sessions, child tasks, unauthenticated LocalDev and API keys cannot configure this feature. Use HTTPS for remote Gateways. Loopback is supported for local development.

```bash
mkdir -p ./notes
agentrt device pair laptop --root ./notes
agentrt device list
agentrt new "Workspace review"
agentrt device run "$DEVICE_ID" --session "$SESSION_ID"
```

Set `DEVICE_ID` and `SESSION_ID` from the pairing and session creation results. Choose a dedicated directory you can share. Volume roots and home directories are rejected. Pairing credentials are stored under `$AGENTRT_HOME/managed/devices/`. Leave the last process running. It connects to the original Gateway with a separate device credential.

| Option | Capabilities advertised by the device |
| --- | --- |
| Default | `read_file` reads visible, regular UTF-8 `.md` and `.txt` files of up to 64 KiB. Links are rejected |
| `--allow-write` | Adds `write_file` to create a new text file of the same type directly in the paired directory. Existing paths cannot be overwritten |
| `--inference` | Runs model steps using local `OPENAI_BASE_URL` and `OPENAI_API_KEY` with compatible Pi 1.10.0. The session still determines the model and state versions |

`--inference` shares the required messages and tool definitions with the device and its model service. The device returns decisions and usage for cloud validation and commit. Model credentials stay on the device. Review where the request data will be sent.

## 2. Review and change placement

In another terminal, inspect `blockers`, published `availableTools`, device tools, provider endpoint and versions. Tools must be available on both sides. Moving inference requires both session `portable` and device `inference` support.

```bash
agentrt --session "$SESSION_ID" placement
agentrt --session "$SESSION_ID" placement tool read_file "$DEVICE_ID"
```

Specifying a target previews the change. Review `current`, `next`, the session, and the selected devices. The session must be idle, authorization active and the target online. Resolve queued, running or approval-pending Turns first. Set `REV` and `DIGEST` to the latest preview’s `revision` and `digest`. You can also append the printed `apply` flags to the same command.

```bash
agentrt --session "$SESSION_ID" placement tool read_file "$DEVICE_ID" --revision "$REV" --confirm "$DIGEST" --yes
```

If the device started with `--inference`, you can change the model location independently. Run the first command, review the model endpoint, then update both variables from this new preview before running the second command.

```bash
agentrt --session "$SESSION_ID" placement harness "$DEVICE_ID"
agentrt --session "$SESSION_ID" placement harness "$DEVICE_ID" --revision "$REV" --confirm "$DIGEST" --yes
```

Use `cloud` in place of the device ID to return a single assignment to the cloud. To move all assignments back together when a device is offline, preview with `agentrt --session "$SESSION_ID" placement cloud`. Both operations require confirmation. Preview again if the login, session, target, directory or model endpoint changes. Applications can display a TypeScript SDK `view` and submit it after user confirmation.

```ts
const session = cloud.open(sessionId);
const view = await session.placement();
await session.configurePlacement(view, { tools: { read_file: deviceId } }, requestId);
```

## 3. Check approval and results

Each device file operation requires approval. Check the tool, device, path and proposed content before approving or denying the request in Web Chat or the CLI.

```bash
agentrt --session "$SESSION_ID" status
agentrt --session "$SESSION_ID" approve "$TURN_ID" "$INTERACTION_ID"
agentrt --session "$SESSION_ID" watch
```

The result returns to the original call and the same Turn continues. **File contents return to the cloud and may enter model context.** The device retains execution receipts. Verify files and records before acting on an uncertain write. While the device is offline the cloud cannot substitute another directory. Restart the original device process and inspect the Turn.

Sessions created with `agentrt new --device "$DEVICE_ID"` can still use `agentrt device run "$DEVICE_ID"` for the separate read-only `device_read_file` tool. Stopping a device process or signing out leaves pairing intact. Use `agentrt device revoke "$DEVICE_ID" --yes` to revoke the pairing. Committed results remain in the original session.
