---
title: "接入 Spring AI"
description: "将具名 ChatClient 接入 Runtime，在 Spring Boot 应用内运行 Agent Worker。"
---

# 接入 Spring AI

在 Spring Boot 应用里配置模型和业务工具。Starter 将选中的 ChatClient 作为提交入口，收到请求后先取得任务回执。执行端从 Runtime 认领该任务，再用模型与工具完成推理。

按 [Java 环境与恢复验证](java-starters.md)准备源码依赖和本地 Runtime。使用已注册的 Agent 定义和对应凭据。

## 配置 Starter

在应用中加入 `com.alibaba.agentrt:spring-ai-durable-starter:0.1.0`。向 Runtime 提供 `harness=spring-ai`、`stateVersion=1` 的 Agent 定义，登记工具名、参数 schema、`route=local` 和审批策略。下面的属性选择已有的 `ChatClient`、`ChatModel` 以及包含 `@Tool` 的 Bean。

```properties
agentrt.durable.endpoint=${AGENTRT_URL}
agentrt.durable.token=${AGENTRT_TOKEN}
agentrt.durable.worker-token=${AGENTRT_WORKER_TOKEN}
agentrt.durable.agent-id=reviewer
agentrt.durable.version=1
agentrt.durable.clients=reviewClient
agentrt.durable.model-bean=provider
agentrt.durable.tool-beans=reviewTools
agentrt.durable.stream=true
```

`clients` 中的 Bean 走受管入口。其他客户端保留原行为。可用逗号分隔多个工具 Bean，也可以不填 `tool-beans`，由 Starter 发现 `ToolCallback` Bean。只负责提交请求的应用可以省略 `worker-token`，另一个具有执行凭据的应用负责认领。

## 通过 ChatClient 提交请求

```java
Consumer<ManagedTurn> onReceipt = turn -> receipts.put(requestId, turn);
var events = reviewClient.prompt(question)
    .advisors(a -> a.param(DurableTurnAdvisor.SESSION, sessionId)
        .param(DurableTurnAdvisor.REQUEST, requestId)
        .param(DurableTurnAdvisor.BUSINESS, Wire.object().put("project", "docs"))
        .param(DurableTurnAdvisor.RECEIPT, onReceipt))
    .stream().chatClientResponse();
```

订阅 `events` 后才提交。`response.context().get(DurableTurnAdvisor.PREVIEW)` 是可丢弃的实时预览，`content()` 只提供已确认的答案。同步入口用 `call().content()`。关闭订阅只停止观察，显式取消调用 `turn.cancel()`。工具用 `ToolContext.getContext()` 读取 `executionId`、`business` 与可修改的 `appState`。

受管入口接受单条用户文本。系统指令、工具与历史来自已发布的定义和会话。内部推理使用独立构建的 ChatClient，请勿为它注册提交 Turn 的 Advisor。

## 验证一次接管

给写操作配置审批，在等待期间重启执行实例。通过保存的请求号[查询回执](../sdk/reference.md)，确认仍是同一 Turn，再批准原调用。若等待期间已开始执行其他工具，按[调用状态](recovery.md)判断下一步。
