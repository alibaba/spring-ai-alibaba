---
title: "Invite collaborators and review actions"
description: "Follow progress, steer tasks, review calls and revoke access using separate identities."
---

# Invite collaborators and review actions

To switch devices, sign in with the same account. To collaborate, invite teammates under their own identities. Participants see authorized progress and act according to their roles.

## Create a shareable session

Use a [CLI signed in to Cloud Agents](../cloud/quick-start.md). Private sessions cannot be converted. Start a shared discussion with an empty history. To use published team roles and business tools, first configure [team access](../cloud/collaboration.md) and create the session with `--team`.

```bash
agentrt new "Discussion" --shared
agentrt invite "$AUTHOR" contributor --days 7
agentrt invite "$REVIEWER" approver
agentrt members
```

Set the variables to the intended member identifiers. Grant `viewer` for observation only. Invitations default to seven days and can last up to 90 days. Invite again to adjust role or duration.

## Work together

1. The owner shares the session ID. Each member signs in to the same service and opens the session using `agentrt open "$SESSION_ID"` or Web Chat.
2. A contributor submits a new question with `send` or adds instructions to the active task with `steer`. Others can follow with `watch`.
3. The approver reviews the original call and its arguments before deciding. If another client has already responded, refresh the [inbox](inbox.md). A pending item accepts one decision.

Revoke a member using `agentrt revoke "$USER_ID" --yes` with the ID from `members`. Revocation disconnects their channels. Previously downloaded content remains with them. Ordinary shared sessions only expose a demonstration review tool. For local approval with two identities, follow the [Web Chat walkthrough](web-chat.md).
