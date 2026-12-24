# Spring AI Starter

`com.alibaba.agentrt:spring-ai-durable-starter` · [框架选型](../README.md) · [接入指南](../../docs/zh/runtime/spring-ai.md) · [English](../../docs/en/runtime/spring-ai.md)

在业务 JVM 中选择要接入的 ChatClient，并用原有的模型和工具 Bean 运行推理。

在 `agentrt.durable` 下配置 `endpoint`、`token`、`agent-id`、`version` 和 `clients`。本机还要承担推理时配置 `worker-token`，仅提交时由另一个匹配的 Worker 认领。确认发布的定义使用 `harness=spring-ai`、`stateVersion=1`。

[适配层](../spring-ai/README.md) · [Java 示例](../../examples/runtime/native-java/README.md)
