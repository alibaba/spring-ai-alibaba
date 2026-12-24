---
title: "Web Chat across devices"
description: "Open CLI sessions in a browser, grant another identity access and handle approvals together."
---

# Web Chat across devices

Web Chat lets you join a conversation in progress. Choose the service that owns the session and authenticate with an authorized identity.

| Service | Default entry | Sign-in |
| --- | --- | --- |
| App Server | `http://127.0.0.1:8100/` | Local user token |
| Cloud Agents | `http://127.0.0.1:18080/chat.html` | Personal platform token |
| Cloud personal workspace | `http://127.0.0.1:18080/personal` | Platform account with agent and workspace management |

For long sessions, Web Chat opens the latest 40 Turns and any older unfinished tasks. Loading earlier messages keeps live updates running. A reopened view uses committed state and events, so live previews can briefly differ between devices.

## Join from another window

1. In the [quick start](../quick-start.md), leave the task waiting for approval and keep the Turn ID printed by the CLI.
2. As owner, run `agentrt --session "$SESSION_ID" share reviewer approver` for the demo identity. Use [platform invitations](../cloud/collaboration.md) for hosted sessions.
3. Sign in from a separate browser profile or private window using `AGENTRT_REVIEW_TOKEN` from `.agentrt/local.env`. Select the shared session and review the tool name and arguments before deciding.
4. Watch the original terminal for updates. A browser refresh should show the decision and subsequent result. To remove access, the owner can run `agentrt --session "$SESSION_ID" share reviewer revoke`.

## Why two views can differ

Clients read the same snapshot and [event stream](events.md). Live text is a temporary preview, so a late joiner may only see committed content. Refresh pending actions if another member just handled a decision. Closing a window disconnects that subscription while work continues.

## Inspect execution locations in the browser

Open the execution location panel in a personal session. Check the service that owns the session, the model endpoint, the target device and its directory. Moving one tool leaves the other tools in place. Resolve pending work and approvals before changing locations. Confirmed changes apply to future Turns.

If the selected device goes offline, the task waits for it. Check the [pairing and device process](../cloud/devices.md) before resubmitting. To continue with another harness, [review and import context](personal.md).

The session directory loads up to 100 entries per page. Opening a session shows the last 40 turns and any older unfinished work. Browse message history in pages of 60 while the live subscription stays connected. Return to the live view to see the latest progress.
