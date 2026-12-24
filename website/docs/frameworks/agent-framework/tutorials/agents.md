---
title: Agents
description: 在 Spring AI Alibaba 2.1.0.1 中配置 ReactAgent 的模型、工具、会话、流式事件和结构化结果。
keywords: [ReactAgent, Agent Framework, 工具权限, 检查点, 流式输出, 结构化输出]
---

# Agents

本页使用 Spring AI Alibaba `2.1.0.1`。先按[快速开始](/docs/quick-start)创建一个能查库存的 Agent，下面的代码沿用其中的 `chatModel` 和 `stockTool`。

`ReactAgent` 接收用户输入，调用模型，并执行模型请求的工具。工具结果会交回模型，供它继续调用工具或生成最终答复。业务流程需要固定的分支、并行步骤或执行顺序时，可以把 Agent 作为图中的节点。 [Graph Core 快速开始](/docs/frameworks/graph-core/quick-start)

## 配置模型、提示和工具

```java
var agent = ReactAgent.builder()
        .name("inventory_agent")
        .model(chatModel)
        .systemPrompt("Use lookup_stock for inventory questions.")
        .tools(stockTool)
        .toolCallLimits(3, 10)
        .build();
```

| 要配置的内容 | 做法 |
| --- | --- |
| 模型和模型参数 | 把构造好的 Spring AI `ChatModel` 传给 `model(...)`。模型名、温度和输出上限在模型客户端中配置。 [模型配置](models.md) |
| 提示 | 用 `systemPrompt(...)` 写角色和约束。用 `instruction(...)` 写任务指令；需要根据请求调整提示时，参考[模型上下文](../advanced/context-engineering.md)。 |
| 工具 | 通过 `tools(...)` 注册 `ToolCallback`，提供用途和输入类型。工具描述会发送给模型。 [工具定义](tools.md) |
| 调用限额 | `toolCallLimits(3, 10)` 将单轮中单个工具的调用上限设为 3，工具调用总量上限设为 10。模型调用次数可以用 `ModelCallLimitHook` 控制。 [Hooks](hooks.md) |

## 调用 Agent

根据调用方需要的结果选入口。同一条用户请求通常只执行一次，选用相应的调用方式即可。

| 需要什么 | 调用方式 |
| --- | --- |
| 最终答复 | `agent.call(input, config)` 返回 `AssistantMessage`，可用 `getText()` 读取。 |
| 消息和业务状态 | `agent.invoke(input, config)` 返回 `Optional<OverAllState>`，用 `state.value("messages")` 等方法读取所需的键。 |
| 模型片段、工具和执行状态 | 使用 [`streamEvents`](#类型化运行事件)。 |
| 等待人工审批时读取暂停信息 | 使用 `invokeAndGetOutput(input, config)`，检查结果是否为 `InterruptionMetadata`，用其中的中断 ID 恢复。 [人工审批与续跑](../advanced/human-in-the-loop.md) |
| 已校验的 Java 对象 | 配置 `outputType(...)` 并使用 [`callStructured`](#结构化输出)。 |

使用 `RunnableConfig` 为这次调用传入会话标识和应用提供的信息。下面是读取完整状态的例子。

```java
import com.alibaba.cloud.ai.graph.RunnableConfig;

var config = RunnableConfig.builder()
        .threadId("inventory-session-42")
        .addMetadata("tenantId", "warehouse-east")
        .build();
var state = agent.invoke("SKU-42 还有多少库存？", config).orElseThrow();
state.value("messages").ifPresent(System.out::println);
```

应用应在身份校验后设置租户等元数据。要跨调用保留进度，接着配置 Saver。

## 续聊、检查点与长期记忆

```java
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;

var conversationalAgent = ReactAgent.builder()
        .name("inventory_conversation")
        .model(chatModel)
        .tools(stockTool)
        .saver(MemorySaver.builder().build())
        .build();

var thread = RunnableConfig.builder().threadId("inventory-session-42").build();
conversationalAgent.call("查一下 SKU-42 的库存。", thread);
var followUp = conversationalAgent.call("刚才查了哪个商品？", thread);
System.out.println(followUp.getText());
```

两次调用复用同一个 Agent、Saver 和 `threadId`。为不同会话分配不同的 `threadId`。示例里的 `MemorySaver` 随进程退出而丢失数据。

| 应用需求 | 配置入口 |
| --- | --- |
| 保存对话和执行位置，重启后继续 | 选择持久化 Saver。为已有 `2.1.0.0` 存储启用大状态优化前，按迁移步骤切换写入格式。 [检查点与恢复](/docs/frameworks/graph-core/core/persistence) · [存量迁移](/docs/frameworks/graph-core/core/checkpoint-rolling-upgrade) |
| 让模型在授权范围内按需召回跨会话信息 | 使用 Store 和作用域内存工具，由应用维护租户和用户命名空间。 [长期记忆](../advanced/memory.md) |
| 保存用户偏好并处理审批后重试 | 使用 JDBC 支持的 `PreferenceMemory`。它支持版本检查和幂等回执。 [记忆示例](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/framework/advanced/MemoryExample.java) |
| 在 Graph 的模型节点管理会话消息 | 使用 Spring AI Session Memory，并为模型节点设置会话 ID。 [Session Memory](memory.md) |

## 工具权限与人工审批

为工具发放应用侧权限时，通过 `toolPermissionPolicy(...)` 配有序规则。下面允许查询库存，其他工具调用按默认拒绝处理。工具仍需通过 `tools(...)` 注册。

```java
import com.alibaba.cloud.ai.graph.agent.permission.ToolPermissionPolicy;
import com.alibaba.cloud.ai.graph.agent.permission.ToolPermissionPolicy.Decision;
import com.alibaba.cloud.ai.graph.agent.permission.ToolPermissionPolicy.Rule;

var permissionPolicy = ToolPermissionPolicy.ordered(
        Decision.DENY,
        Rule.tool("lookup_stock", Decision.ALLOW));

var guardedAgent = ReactAgent.builder()
        .name("guarded_inventory")
        .model(chatModel)
        .tools(stockTool)
        .toolPermissionPolicy(permissionPolicy)
        .build();
```

规则按声明顺序匹配。需要人工决定的工具使用 `Decision.REVIEW`，配置 Saver 并走审批与恢复流程。接入审批界面时，用原 `threadId` 与中断 ID 提交决定。修改工具参数后的调用仍会检查权限。 [权限、审批与恢复](../advanced/human-in-the-loop.md) · [可运行的权限示例](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/framework/advanced/ToolPermissionsExample.java)

## 结构化输出

当下游代码需要 Java 对象时，用 `outputType(...)` 声明结果类型，再用 `callStructured(...)` 获取校验后的结果。普通 `call(...)` 的返回类型仍是 `AssistantMessage`。

```java
record ContactInfo(String name, String email) {
}

var extractor = ReactAgent.builder()
        .name("contact_extractor")
        .model(chatModel)
        .outputType(ContactInfo.class)
        .build();
var contact = extractor.callStructured(
        "提取联系人：李明，邮箱 li@example.com。", ContactInfo.class);
System.out.println(contact.email());
```

默认策略按模型和 Schema 选择原生结构化输出、工具或提示词。需要定制字段约束时使用 `outputSchema(...)` 传入 JSON Schema。需要暂停等待审批时，先用图输出接口处理暂停和恢复，再从本次输出读取结构化结果。 [策略、校验与纠错](structured-output.md) · [发布版示例](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/framework/tutorials/StructuredOutputExample.java)

## 类型化运行事件

`streamEvents` 返回 Reactor 的 `Flux<RunEvent>`。下面使用已有的 `agent` 和 `config`，按模型调用 ID 显示非空文本片段。

```java
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.StreamOptions;

agent.streamEvents("查一下 SKU-42 的库存。", config, StreamOptions.defaults())
        .doOnNext(event -> {
            if (event.data() instanceof RunEvent.ModelDelta delta && delta.text() != null) {
                System.out.printf("[%s] %s%n", delta.modelCallId(), delta.text());
            }
        })
        .blockLast();
```

默认选项提供根运行生命周期和模型消息。UI 可以按 `modelCallId` 合并片段，用 `MODEL_COMPLETED` 读取一次模型调用的最终消息和用量，用根 `RUN_COMPLETED` 获取整次执行的状态。要观察工具、子 Agent 和其他事件，按需选择 `StreamOptions`。

每次订阅 `streamEvents` 都会启动一次执行。需要让多个视图观察同一次执行时，使用 `eventRun`。 [类型化事件与单次执行的多个视图](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/docs/streaming-events.md) · [Agent 流式示例](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/framework/tutorials/AgentEventStreamingExample.java)

## 根据业务选择下一步

| 遇到的情况 | 推荐的配置或示例 |
| --- | --- |
| 对话太长，或需要给主备模型设置不同的输入预算 | 配置 `ContextWindowPolicy` 和模型路由。需要跨恢复保留摘要时配置会话压缩；大工具结果可按页归档。 [上下文工程](../advanced/context-engineering.md#context-management) |
| 工具太多，模型只需要看到相关工具 | 配置工具筛选或 `DeferredToolCatalog`，先发现工具，再按需加载定义。需要按任务读取技能时使用 Skills。 [延迟加载工具](../advanced/context-engineering.md#deferred-tools) · [Skills](skills.md) |
| 子 Agent 只应收到少量业务字段 | 通过 `AgentToolContext` 声明可转发的字段和返回值。需要监督者、路由或并行协作时，使用多智能体模式。 [委派给子 Agent](../advanced/agent-tool.md) · [多智能体](../advanced/multi-agent.md) |
| 回答必须基于业务知识库 | 把检索器接到工具或 Graph 检索节点。 [Agentic RAG](../advanced/rag.md) · [百炼 RAG 示例](https://github.com/alibaba/spring-ai-alibaba/tree/v2.1.0.1/examples/bailian-rag) |
| 需要根据请求改写模型参数、提示或工具行为 | 在指定生命周期添加 Hook。在单次模型或工具调用前后使用 Interceptor。 [Hooks 与拦截器](hooks.md) |
| 需要处理图片、音频或生成多模态制品 | 使用支持相应媒体的模型，并按工作流保存和读取制品。 [多模态指南](/docs/frameworks/multimodality) |

[查看 2.1.0.1 的 Agent 示例源码](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/framework/tutorials/AgentsExample.java) · [完整发行说明](https://github.com/alibaba/spring-ai-alibaba/releases/tag/v2.1.0.1)
