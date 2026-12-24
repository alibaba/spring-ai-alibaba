---
title: "Core concepts"
description: "Distinguish an agent definition, a harness, a worker, a session, a task and a tool environment."
---

# Core concepts

A task can outlive the process running it. In the [quickstart](quick-start.md), approval still reaches the original task after the server restarts because the session and execution progress are stored outside the process.

## Tasks and workers

Runtime saves the input and returns a receipt. A worker then claims the task, reads its progress, runs the agent and commits results. While the task waits for approval, its record stays in storage and the worker can take other work.

[Runtime architecture](runtime/architecture.md) · [Framework integration options](runtime/harnesses.md)

## Who decides what happens next?

- An **agent definition** describes instructions, model, tools and configuration version. Many sessions can use one definition.
- A **harness** assembles context, calls the model and interprets tool requests. Spring AI applications, Pi and Codex each have their own loop.
- An **agent worker** hosts a harness, claims work from Runtime and submits results. Compatible replicas can serve multiple agents.
- **Durable Runtime** stores progress and grants execution rights. It can run inside App Server or as a standalone service.
- A **Hands worker** optionally runs tools in a separate environment. Tools can also run in the application or in a remote business service.

## How do users find the same task?

A session can contain multiple conversation threads. Each new request creates a logical task, called a Turn, within one thread. A Turn may span multiple model calls, tools and worker processes.

| Keep this identifier | Use it to |
| --- | --- |
| `sessionId` | Reopen a session, its history and current state |
| `requestId` | Recover a receipt after losing the response |
| `turnId` | Inspect, steer or cancel that task |
| `cursor` | Resume reading events within the same service and access scope |

In the [Cloud Agents HTTP API](cloud/api.md), `runId` identifies the logical task users see. Native Runtime execution attempts have their own identifiers. See [sessions and turns](runtime/sessions.md).
