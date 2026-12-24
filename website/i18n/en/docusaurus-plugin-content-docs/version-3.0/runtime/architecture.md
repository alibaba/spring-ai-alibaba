---
title: "Durable Runtime architecture"
sidebar_label: "Architecture"
description: "Trace a request through Durable Session, Durable Execution, the harness and workers."
---

# Durable Runtime architecture

Runtime separates accepting a request from executing it. A client submits input to the session API and can disconnect once it has a durable receipt. An Agent Worker running the framework or harness claims the task through the execution API, calls the model, uses tools and commits progress to Runtime.

[Session events](event-log.md) · [Scheduling and takeover](scheduling.md) · [Recovery boundaries](recovery.md) · [Protocols](protocol.md)

![Session, execution, Agent Worker, tools and storage](/img/docs-3.0/runtime.svg)

## Inside the runtime

**[Durable Session](sessions.md)** serves clients. It manages sessions, request receipts, ordering within a thread, visible history, commands and event cursors. A snapshot exposes committed state.

**[Durable Execution](scheduling.md)** serves workers. It selects runnable Turns, grants time-limited ownership, records model and tool steps, and tracks approvals, timers and callbacks. It rejects late writes from workers that lost ownership.

Both use the same persistent store. App Server combines them in one process. A shared installation can scale them separately while keeping them on the same database.

[Subscriptions and long sessions](subscriptions.md) · [Dispatch and claims](dispatch.md)

## Who runs the agent

1. The app receives user input. A direct SDK calls the Session API. In a hosted deployment the Gateway sends it to Agent Service for authorization, binding resolution and submission.
2. An Agent Worker claims a Turn matching its tenant, harness, state version and model route. Accepted requests queue if no worker is available. The deployment system provides instances.
3. The harness in the worker assembles context, calls the model and selects tools and arguments. The adapter reports resumable steps and outcomes to the runtime.
4. The worker can release capacity while waiting for an external result. Once it is committed, a compatible instance reads the checkpoint, attaches the result by call ID and continues the original Turn.

## Who starts the worker?

| Deployment | Who provides instances | Where to connect |
| --- | --- | --- |
| [Java integration](java-starters.md) | The starter can launch a worker in the application JVM | Submission and execution code connect to Runtime separately |
| [Local App Server](app-server.md) | The server embeds Pi or TypeScript and can supervise Codex or Java subprocesses | Clients connect to App Server |
| [Self-hosted Runtime](deployment.md) | Your team deploys workers for its chosen harness. Replicas can serve multiple agents | Clients use the session endpoint. Workers use the execution endpoint |
| [Cloud Agents](../cloud/overview.md) | The platform provides replicas of one Pi version and authorizes cloud tools and devices | Clients use the Gateway |

Runtime grants execution to eligible instances. If a Turn stays queued, check worker availability, tenant, harness, state version and model route. More client connections do not increase execution capacity.

## How frameworks, hosting and clients use Runtime

- **[Framework integrations](harnesses.md)** determine when to commit model decisions, tool calls and application state. For a new harness, the [adapter](adapter.md) restores those records into a context the harness can use.
- **[Cloud Agents](../cloud/overview.md)** checks access and binds an agent version and workspace before submitting work. Platform-managed Pi workers use the same execution mechanism to claim tasks.
- **[Clients and collaboration](../sdk/overview.md)** use the session API to read snapshots, resume subscriptions and send controls. A second client can continue the task without connecting to the worker running it.
