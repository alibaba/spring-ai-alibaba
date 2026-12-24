---
title: "Clients & Collaboration"
description: "Use the CLI, Web Chat, ACP and Agent SDK to follow sessions across clients, collaborate and choose where work runs."
---

# Clients & Collaboration

**Start a task in the CLI, close the terminal, approve a tool call in your browser and add instructions from an editor.** [Durable Session](../runtime/sessions.md) stores the conversation and events. [Durable Execution](../runtime/scheduling.md) keeps the original task moving in the background. Each client opens the same session on the same service to see the progress it is authorized to read.

With [Cloud Agents](../cloud/overview.md), you can invite others into a session. Members sign in with their own identities and use their roles to follow progress, contribute or approve actions.

[Get started](quick-start.md) · [Invite members](collaboration.md) · [Inbox](inbox.md) · [Compare client SDKs](reference.md)

![Applications, CLI, Web Chat and editors connect to a local App Server or Cloud Agents through the Agent SDK](/img/docs-3.0/modules.svg)

Applications start with the [session SDK](reference.md). Server developers can integrate a [framework](../runtime/harnesses.md) or a [tool executor](../runtime/tools.md). Clients only need the service endpoint and caller credentials.

## Choose where the session lives

| Aspect | Local App Server | Cloud Agents |
| --- | --- | --- |
| Best for | Development on your machine with Pi, Codex or another integrated harness | Background execution, hosted resources, personal memory and team access |
| Default endpoint | `http://127.0.0.1:8100` | Self-hosted Gateway at `http://127.0.0.1:18080` |
| Start here | [Start and sign in to App Server](../quick-start.md) | [Sign in and initialize a personal agent](../cloud/quick-start.md) |
| When your computer shuts down | Restart the service with the same data directory to resume | Cloud work continues. Steps assigned to your device wait for it to reconnect |

Each service stores its own sessions and permissions. Use your own credentials to reopen a session. Collaborators need the [appropriate role](../cloud/collaboration.md). Use `createSession` only to start a new conversation.

## Choose a client

| Goal | Entry point |
| --- | --- |
| Submit, retrieve or cancel requests | [CLI](cli.md) · Find a task by request ID |
| Browse history, inspect tool arguments and approve actions | [Web Chat](web-chat.md) · Sign in to the same service |
| Work in an editor | [ACP](acp.md) · Reopen a session with `session/load` |
| Integrate sessions into an application | [TypeScript SDK](typescript.md) or [Java SDK](java.md) · Submit requests and [subscribe to events](events.md) |

The **Agent SDK** in this section is a session client. To implement reasoning or register business methods, start with [Agent Runtime integrations](../runtime/harnesses.md).

## Switching clients, execution locations or services

- **Switch clients.** Open the same session, read a snapshot and follow new events. Task IDs and pending approvals stay intact.
- **Use your computer with a hosted agent.** Pair a device. While your private session is idle, choose [where model steps and tools run](../cloud/devices.md) independently. Session history remains in the cloud.
- **Move from hosted Pi to local Codex.** [Review and import selected context](personal.md). The target creates a new linked session. The original task and permissions stay at the source.
