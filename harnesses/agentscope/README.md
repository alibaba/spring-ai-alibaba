# AgentScope Java Adapter

`com.alibaba.agentrt:agentscope-adapter` · [框架选型](../README.md) · [接入指南](../../docs/zh/runtime/agentscope.md) · [English](../../docs/en/runtime/agentscope.md)

应用通过 DurableScopeAgent 提交原生消息，Worker 用 HarnessAgentAdapter 或 AgentScopeAdapter 接入执行循环。

接管时需要恢复消息、已提交的工具结果及显式导出的应用状态。依赖本地文件时要保留原工作区。接入 Spring Boot 见 [AgentScope Starter](../agentscope-starter/README.md)，恢复验证见 [Java 示例](../../examples/runtime/native-java/README.md)。
