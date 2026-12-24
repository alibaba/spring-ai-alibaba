---
title: "Java setup and recovery test"
sidebar_label: "Verify Java recovery"
description: "Use your native framework and business tools with durable decisions, approval and recovery."
---

# Java setup and recovery test

A Java application can host a Worker in its own JVM. Business code submits through a Spring AI `ChatClient` or an AgentScope `Msg`. The Worker claims authorized Turns and calls the provider through a separate model client. Runtime persists each complete decision before authorizing the tool and matches results by call ID.

Applications that only call a deployed Agent can use the [client SDK](../sdk/java.md). Implement a [Harness Adapter](adapter.md) when adding a new framework.

> Check your source tree for `examples/runtime/native-java` and `harnesses/agentscope-starter`. If your revision lacks these modules, try the [local recovery walkthrough](../quick-start.md) first.

## Verify recovery across JVMs

Complete the [source build](../quick-start.md) and install JDK 17 or later and Maven. Run from the standalone branch root.

```bash
mvn -T2 -f runtime/pom.xml -Pagentscope \
  -Dagentrt.test.cli="$PWD/clients/cli/dist/index.js" install
```

The The Spring AI and AgentScope samples under `examples/runtime/native-java` use deterministic model fixtures, a real App Server and SQLite. The first JVM leaves the Turn awaiting approval. A second JVM opens the same directory and reuses the session and request IDs. Tests verify one Turn, zero tool executions before approval, and matching call IDs after approval. The AgentScope example also checks two calls to the same tool.

## Spring AI

[Configure the Spring AI starter](spring-ai.md) and select the ChatClient, model and tool beans.

## AgentScope Java

[Configure the AgentScope starter](agentscope.md) to work with native Msg and Toolkit APIs.

## Local and production deployments

`LocalAppServer.start(cliPath, projectDataDir, definition)` starts a loopback Node service and exposes `endpoint()`, `userToken()` and `workerToken()`. The application starts the JVM Worker. Give each project a private data directory and close the service with `try-with-resources`. In production, connect to an existing Runtime and scope claims by Agent ID, definition version and state version.

For Codex inference with JVM tools, register functions with `HandsWorker` from `hands-sdk`. Bind the tools with `route=hands` and `target=java-tools`. A local SQLite database records intent before execution and stores the receipt. On interruption, reconcile using `executionId`. Unverifiable actions require review. With native Codex installed, add `-Dagentrt.test.codex="$(command -v codex)"` to the command above for the bridge test.
