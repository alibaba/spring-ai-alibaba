---
title: "Integrate agent frameworks and harnesses"
sidebar_label: "Integration options"
description: "Decide where to write agent code, which component runs it and what recovery covers."
---

# Integrate agent frameworks and harnesses

[Runtime](architecture.md) persists tasks and schedules execution. The framework or harness builds context, calls the model and selects tools. The key question is **which steps Runtime can record and where a replacement worker can resume**.

A starter or App Server integration can commit progress between model turns and tool calls. With CLI delegation, Runtime can resume the delegated task while the original assistant keeps its own conversation.

| Framework or integration | Entry point | What survives a process restart |
| --- | --- | --- |
| Spring AI | [`spring-ai-durable-starter`](spring-ai.md) with named `ChatClient`, model and tool beans | Look up the task by request ID and reuse committed model decisions and tool results |
| AgentScope Java | [`agentscope-durable-starter` or `agentscope-adapter`](agentscope.md) with `DurableScopeAgent` | Rebuild context from native messages and confirmed parallel call results |
| Pi Coding Agent | [`agentrt server --harness pi`](pi.md) | Rebuild a Pi session from messages, tool calls, compaction summaries and pinned resources |
| Codex | [`agentrt server --harness codex`](codex.md) | Resume the saved native thread and return results by call ID |
| An existing Pi or Codex CLI | [Pi extension or Codex MCP](pi-codex.md) | Retrieve tasks delegated to Runtime. The outer assistant owns its conversation |
| Custom TypeScript or Java program | [`defineProgram` or `DurableProgram`](programs.md) | Recover committed named steps and explicitly saved application state |

## My application owns the model and tools

In Spring AI, your application still defines the `ChatClient`, `ChatModel` and business tools. The starter submits user messages. A worker can start inside that same application, claim a task from Runtime and call the configured model. Business code never needs to locate a worker.

You can also deploy the two roles separately. The entry point holds submission credentials. Execution instances have worker credentials and the model and tool configuration. Use matching agent IDs, definition versions and Runtime endpoints. Tasks queue until an eligible worker connects. [See Java configuration](java-starters.md).

## I only need to move a tool

[Register the tool](integration-tools.md) and choose its execution location and approval policy.

Keep the existing harness. In-process tools can call local methods. Use a [Hands worker](tools.md) for a tool in another network or JVM. A connector can submit and query work on an existing remote job service. Tools in one task can use different execution paths.

## My platform already provides an agent

Call a published agent with a [client SDK](../sdk/overview.md). To publish an agent on hosted Pi, configure its model, instructions, tools and workspace in [Cloud Agents](../cloud/agents.md). To keep running your own Spring AI, AgentScope or Codex harness, [deploy Runtime directly](deployment.md).

Once you have integrated tools and state, [run locally](app-server.md). Then use the [production guide](production.md) to separate submission and execution and verify a worker takeover.
