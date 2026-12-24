---
title: "Agent Runtime overview"
sidebar_label: "Overview"
description: "Learn how Runtime persists sessions, schedules work and recovers tasks. Connect an agent framework, host agents for a team and collaborate across clients."
slug: /
---

# Agent Runtime overview

**Agent Runtime keeps an agent task alive across disconnects and process restarts.** You can close the terminal after submitting a request. A worker can release resources while it waits for approval. Once you approve the action, another worker can pick up the same task even if the original process has exited.

[Quickstart](quick-start.md) · [Runtime architecture](runtime/architecture.md) · [Frameworks and harnesses](runtime/harnesses.md)

![Clients, sessions, execution and Workers](/img/docs-3.0/runtime.svg)

## How Runtime keeps a task running

When Runtime accepts a request, it creates a task called a Turn in the session and returns a receipt. Clients and workers interact with that Turn through two interfaces.

- **[Durable Session](runtime/sessions.md)** lets a client find the task again. Reopen the session to see committed messages, tool progress and pending approvals. Resume the [event stream](runtime/event-log.md) from the last cursor.
- **[Durable Execution](runtime/scheduling.md)** lets another worker take over. Runtime records completed steps, tool calls and wait conditions, then schedules work for a compatible worker. The worker can reuse committed results. If an external action has no receipt, [check its outcome](runtime/recovery.md) before retrying.

In the [local recovery exercise](quick-start.md), submit a task that needs approval, restart the server and approve the action in your browser. The receipt still points to the same `turnId`.

## Connect an agent to Runtime

A harness assembles context, calls the model and selects tools. The worker hosting it claims tasks from Runtime and commits progress at steps such as model decisions and tool calls. The integration determines where execution can resume.

| How you run your agent | How to connect it |
| --- | --- |
| You write the reasoning logic and tools in Java | Use the [Spring AI](runtime/spring-ai.md) or [AgentScope](runtime/agentscope.md) starter to launch a worker with the application |
| You use Pi or Codex | Let [App Server](runtime/app-server.md) launch [Pi](runtime/pi.md) or [Codex](runtime/codex.md), or [delegate selected tasks](runtime/pi-codex.md) from your usual CLI |
| Your team maintains its own harness | Build a [harness adapter](runtime/adapter.md) to save state, restore the loop and deliver tool results |

An application that only submits requests, follows progress and handles approvals can use the [session SDK](sdk/reference.md). [Compare integrations and SDKs](choose.md).

## Host agents and collaborate across clients

![Deployment boundaries for local, self-hosted and Cloud Agents installations](/img/docs-3.0/architecture-en.svg)

**[Cloud Agents](cloud/overview.md)** adds hosting on top of Runtime. Your team publishes agent versions and assigns workspaces and tool permissions. The platform supplies Pi workers. You can also [deploy Runtime independently](runtime/deployment.md) to run a framework of your choice.

**[Clients & Collaboration](sdk/overview.md)** builds on the sessions and events that Runtime stores. With either App Server or Cloud Agents, start a task in the CLI, follow it in Web Chat and continue in an editor. When switching clients, open the same session on the same service. Separate services keep their own data, so switching services requires an [explicit transfer of selected context](sdk/personal.md).
