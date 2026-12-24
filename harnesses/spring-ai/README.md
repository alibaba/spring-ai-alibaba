# Spring AI Adapter

`com.alibaba.agentrt:spring-ai-adapter` · [框架选型](../README.md) · [接入指南](../../docs/zh/runtime/spring-ai.md) · [English](../../docs/en/runtime/spring-ai.md)

SpringAiAdapter 将受管模型调用和工具步骤接入 Runtime。SpringMessages 处理原生消息，DurableToolAdvisor 关联工具调用与结果。

开发业务应用时从 [Spring AI Starter](../spring-ai-starter/README.md) 选择要托管的 ChatClient。维护适配器时，核对模型已作出决策但工具仍在等待、并行工具只有部分完成两种恢复路径。
