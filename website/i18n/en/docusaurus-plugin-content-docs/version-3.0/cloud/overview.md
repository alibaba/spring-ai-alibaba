---
title: "Cloud Agents overview"
description: "Host multiple agents on a fixed Pi version. Manage resources, access, versions and sessions on Durable Runtime."
---

# Cloud Agents overview

**Cloud Agents is a self-hostable platform built on [Durable Runtime](../runtime/architecture.md).** Runtime persists sessions, schedules tasks and resumes interrupted work. Cloud Agents manages who can use an agent, which release a session runs and which models, tools and workspaces it can access.

The platform runs Pi 1.10.0. Teams publish agents by configuring instructions, models, skills and MCP servers. Multiple agents can share Pi workers. Each worker loads resources according to the session’s version and permissions.

| Goal | Start here |
| --- | --- |
| Use an existing platform | [Sign in, initialize a personal agent and submit a task](quick-start.md) |
| Configure a team agent | [Definitions and versions](agents.md) · [Workspaces and skills](workspace.md) · [Memory](memory.md) · [Member roles](collaboration.md) |
| Operate a platform | [Deploy](deployment.md) · [Check models and tools, upgrade and roll back](operations.md) |
| Call a hosted agent from your application | [Session HTTP API](api.md) · [Client SDKs](../sdk/overview.md) |

Before publishing, verify [model and tool environments](tools.md), then open a session to inspect its bindings. Operators can use [session and grant checks](sessions.md) to diagnose access and execution issues.

## One endpoint, two request paths

![Gateway routes resource and session requests separately. Agent Service delegates to Runtime and workers claim work.](/img/docs-3.0/cloud.svg)

**Resource management.** Gateway sends these requests to Control Plane. Administrators use Console to manage identity, model connections, environments and policies. Developers publish agent and workspace versions. RocketMQ carries change notifications to the execution side.

**Session traffic.** Gateway sends these requests directly to Agent Service. It checks user access, resolves session bindings and grants execution authority. Runtime stores the request, progress and wait conditions. An eligible Pi worker claims the Turn and calls the model. Tools run in authorized environments. Clients can disconnect and later [follow the same work](../sdk/events.md) through the same endpoint.

Users follow progress through the [session API](api.md). The platform uses [RocketMQ](../runtime/dispatch.md) to notify Workers. These paths scale independently, so client connection counts and Pi replica counts can differ.

## Who chooses what runs?

- **Operators** pin the harness version, configure model routes and deploy Pi and tool workers. Scale by adding replicas of the same version.
- **Agent publishers** choose business settings. New sessions use the selected release. Existing sessions keep their original version while tool access remains subject to current authorization.
- **Session users** follow progress, approve actions and cancel tasks. Eligible private sessions also let owners choose [where model steps and tools run](devices.md) independently.

## When to deploy Runtime directly

To run a Spring AI application, an AgentScope JVM or Codex as the reasoning engine, [connect it to Agent Runtime](../runtime/harnesses.md). If only a tool needs access to your network, keep hosted Pi and connect the authorized tool environment. Use [Clients & Collaboration](../sdk/overview.md) to reach published agents from different clients.
