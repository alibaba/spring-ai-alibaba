---
title: "Java 环境与恢复验证"
sidebar_label: "Java 恢复验证"
description: "保留原生客户端和业务工具，通过 Starter 将模型决策、审批和工具结果交给 Durable Runtime。"
---

# Java 环境与恢复验证

已经有 Java Agent 的应用可以在自己的 JVM 内启动 Worker。业务代码继续用 `ChatClient` 或 AgentScope `Msg` 发起请求，Worker 从 Runtime 认领获授权的 Turn。独立的模型客户端负责推理。Runtime 先保存完整的工具决定，获得审批后才让 Worker 执行，再按调用 ID 把结果交给后续推理。

如果应用只调用已部署好的 Agent，直接使用[客户端 SDK](../sdk/java.md)。扩展新框架时才需要实现 [Harness Adapter](adapter.md)。

> 运行前确认源码包含 `examples/runtime/native-java` 与 `harnesses/agentscope-starter`。若检出的版本尚未包含这些模块，先用[本地快速体验](../quick-start.md)验证恢复。

## 先验证跨 JVM 恢复

完成[源码构建](../quick-start.md)，准备 JDK 17 及以上版本和 Maven。从独立分支根目录执行以下命令。

```bash
mvn -T2 -f runtime/pom.xml -Pagentscope \
  -Dagentrt.test.cli="$PWD/clients/cli/dist/index.js" install
```

`examples/runtime/native-java` 下的 Spring AI 和 AgentScope 示例使用本地模型替身、真实 App Server 和 SQLite。第一次启动时，Agent 生成工具请求并停在审批处。第二个 JVM 用相同目录、会话 ID 和请求 ID 重新连接，批准原调用。测试检查只有一个 Turn、审批前没有执行工具，替换进程能拿到原来的调用 ID。AgentScope 示例还验证两个同名调用的独立结果。

## Spring AI

[配置 Spring AI Starter](spring-ai.md)，指定接入的 ChatClient、模型和工具 Bean。

## AgentScope Java

[配置 AgentScope Starter](agentscope.md)，使用 Msg 和 Toolkit 提交与恢复任务。

## 本地运行与生产部署

本地可调用 `LocalAppServer.start(cliPath, projectDataDir, definition)`。它只启动一个回环地址上的 Node 服务，返回 `endpoint()`、`userToken()` 和 `workerToken()`。Java Worker 随应用启动。请使用项目专属的私有数据目录，通过 `try-with-resources` 关闭服务。生产部署使用已有 Runtime 地址，按 Agent ID、定义版本和状态版本限制认领范围。

若推理由 Codex 负责，JVM 只需托管业务工具。使用 `hands-sdk` 的 `HandsWorker` 注册工具，把工具绑定到 `route=hands`、`target=java-tools`。本地 SQLite 先记录执行意图，再保存回执。中断后用 `executionId` 查证已有操作，无法查证时交由人工处理。在安装了原生 Codex 的机器上可增加 `-Dagentrt.test.codex="$(command -v codex)"` 运行对应示例。
