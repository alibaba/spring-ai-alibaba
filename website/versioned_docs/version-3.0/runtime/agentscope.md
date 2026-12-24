---
title: "接入 AgentScope Java"
description: "用原生 Msg 和 Toolkit 接入可恢复的推理与工具调用。"
---

# 接入 AgentScope Java

应用负责提供模型、上下文中间件和工具。通过 Starter 可以让 Java 进程执行 Harness，并将原生输入、工具调用和业务状态交给独立 Runtime 保存。

按 [Java 环境与恢复验证](java-starters.md)准备源码依赖和本地 Runtime。使用已注册的 Agent 定义和对应凭据。

## 配置 Starter

在独立应用中引入 `com.alibaba.agentrt:agentscope-durable-starter:0.1.0`。使用 `harness=agentscope-harness`、`stateVersion=1` 的定义。注册 `Model`、可选的 `MiddlewareBase`，并把本地工具注册到 `Toolkit` Bean 中。准备可重新挂载的工作目录。

```properties
agentrt.agentscope.endpoint=${AGENTRT_URL}
agentrt.agentscope.token=${AGENTRT_TOKEN}
agentrt.agentscope.worker-token=${AGENTRT_WORKER_TOKEN}
agentrt.agentscope.agent-id=reviewer
agentrt.agentscope.version=1
agentrt.agentscope.workspace=${WORKSPACE}
```

注入 `DurableScopeAgent`，为同一次业务请求保留同一条消息的 ID。

## 提交一条原生消息

```java
var msg = Msg.builderForRole(MsgRole.USER).id(requestId).textContent(question).build();
Mono<Msg> answer = agent.session(sessionId).call(msg);
```

需要先拿回执时，改用 `agent.session(sessionId).submit(msg, business)`。入口接受单条文本消息。HarnessAgent 在模型调用前运行上下文中间件，Runtime 保存该步骤的原生消息并独占执行日志。内置 Shell、文件工具和框架独立日志在这条路径关闭。审批后的本地调用经 Toolkit 执行。

在中间件或工具中，从 `RuntimeContext` 读 `business`、`workspace`，原地更新 `context.<ObjectNode>get("appState")`。只有显式写入的 JSON 状态随步骤一并提交。静态字段、进程内对象、凭据和工作区文件需要应用另行管理。两个示例分开构建，避免 Spring AI 2.1 与 AgentScope 2.1.0-beta2 的 JSON Schema 库版本冲突。

## 验证两次同名调用

在示例中让一个回答产生两次同名工具调用。批准前结束第一个 JVM，重启后核对两个调用 ID。每个结果应当回填到对应的原生消息中。若使用持久化工作目录，接管实例还需要访问同一份文件。
