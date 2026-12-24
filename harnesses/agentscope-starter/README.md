# AgentScope Java Starter

`com.alibaba.agentrt:agentscope-durable-starter` · [框架选型](../README.md) · [接入指南](../../docs/zh/runtime/agentscope.md) · [English](../../docs/en/runtime/agentscope.md)

为 Spring 应用装配 DurableScopeAgent。提供 Model、Toolkit 和按需注册的中间件，再关联已发布的 Agent 定义。

在 `agentrt.agentscope` 下设置 `endpoint`、`token`、`agent-id`、`version`、`workspace` 及执行侧的 `worker-token`。定义使用 `harness=agentscope-harness`、`stateVersion=1`。进程重启后重新挂载原工作区，按相同的请求 ID 找回任务。

[适配层](../agentscope/README.md) · [Java 示例](../../examples/runtime/native-java/README.md)
