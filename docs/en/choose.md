---
title: "Choose an integration and SDK"
description: "Choose a starter, App Server, Cloud Agents or a client SDK based on what you want to build."
---

# Choose an integration and SDK

Runtime exposes two interfaces. Applications submit tasks and follow events through the session API. Workers claim tasks and commit progress through the execution API. Choose an SDK based on which side your code handles. One application can do both.

| Goal | Use | Who starts the worker |
| --- | --- | --- |
| Build an agent with Spring AI | [Spring AI starter](runtime/spring-ai.md) and a native `ChatClient` | Your application or a separate Spring Boot process |
| Implement tools in AgentScope Java | [AgentScope starter](runtime/agentscope.md) and `Toolkit` | Your JVM |
| Build with Pi or Codex | App Server integration for [Pi](runtime/pi.md) or [Codex](runtime/codex.md) | App Server locally, your deployment system for external workers |
| Start background work from an assistant | [Pi extension or Codex MCP](runtime/pi-codex.md) | The target service provides a worker for the delegated task |
| Publish agent configurations for a team | [Cloud Agents](cloud/quick-start.md) | The platform runs a pinned Pi version |
| Build a custom UI | [TypeScript](sdk/typescript.md) or [Java client SDK](sdk/java.md) | The target service runs the agent. Clients use its session API |
| Work directly with an agent | [CLI, Web Chat or ACP](sdk/quick-start.md) | The service you connect to |

## Does one Java application need two SDKs?

The starter can submit work when your application calls the managed `ChatClient` directly. Add a client SDK when a separate UI or service needs to create sessions, steer tasks or read events independently. Both sides work through the service endpoint, user identity, session and request IDs. Neither needs the worker’s address.

## When do I need the underlying protocols?

Use a [Harness Adapter](runtime/adapter.md) to add recovery to a new framework. Use [Hands](runtime/tools.md) to place a tool in another network. Consult the [runtime protocols](runtime/protocol.md) when running infrastructure or implementing a worker in another language.
