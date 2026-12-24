---
title: "Agent Runtime 概览"
sidebar_label: "概览"
description: "了解 Runtime 如何保存会话、调度任务并在中断后恢复，如何接入 Agent 框架，以及如何托管 Agent 和跨端协作。"
slug: /
---

# Agent Runtime 概览

**Agent Runtime 为 Agent 提供持久执行能力。** 用户提交请求后可以关闭终端。Agent 等待审批时可以释放执行资源。即使原来的执行实例已经退出，审批通过后，新的实例也能接着处理同一项任务。

[快速开始](quick-start.md) · [核心架构](runtime/architecture.md) · [接入框架与 Harness](runtime/harnesses.md)

![客户端、会话、执行与 Worker](/img/docs-3.0/runtime-zh.svg)

## Runtime 如何让任务继续执行

Runtime 受理请求时，会在会话中创建一项任务（Turn），并给调用方返回回执。之后，用户和执行实例分别通过两个接口参与这项任务。

- **[Durable Session](runtime/sessions.md)** 让用户能找回任务。客户端可以打开原会话，查看已提交的消息、工具进度和待审批事项，从上次的游标继续[订阅事件](runtime/event-log.md)。
- **[Durable Execution](runtime/scheduling.md)** 让执行实例能接手任务。Runtime 记录已完成的步骤、工具调用和等待条件，调度兼容的 Worker 继续执行。已提交的结果可以复用，回执不明的外部操作需要[先查证](runtime/recovery.md)。

在[本地恢复实验](quick-start.md)中，你可以提交一项需要审批的任务，重启服务，再从浏览器批准。重新查询回执时，`turnId` 仍然相同。

## 把 Agent 接入 Runtime

Harness 负责组织上下文、调用模型和选择工具。接入 Runtime 后，承载 Harness 的 Worker 主动认领任务，在模型决策和工具调用等关键步骤提交进度。接入方式决定了中断后能从哪里继续。

| 你的 Agent 如何运行 | 接入方式 |
| --- | --- |
| 在 Java 应用中编写推理逻辑和业务工具 | 使用 [Spring AI](runtime/spring-ai.md) 或 [AgentScope](runtime/agentscope.md) Starter，Worker 可以和应用一起启动 |
| 以 Pi 或 Codex 运行 Agent | 由 [App Server](runtime/app-server.md) 启动 [Pi](runtime/pi.md) 或 [Codex](runtime/codex.md)，也可以从原 CLI [委派选定的任务](runtime/pi-codex.md) |
| 由团队维护自己的 Harness | 开发 [Harness Adapter](runtime/adapter.md)，定义哪些状态要保存、怎样恢复和交还工具结果 |

只需要在应用中提交请求、接收进度和处理审批时，使用[会话 SDK](sdk/reference.md)即可。[比较接入方式与 SDK](choose.md)

## 托管 Agent 与跨端协作

![本地运行、自建 Runtime 和 Cloud Agents 的部署边界](/img/docs-3.0/architecture-zh.svg)

**[Cloud Agents](cloud/overview.md)** 在 Runtime 之上提供托管服务。团队可以发布 Agent 版本、分配工作区和工具权限，由平台提供 Pi Worker。需要自己选择和部署执行框架时，也可以[独立部署 Runtime](runtime/deployment.md)。

**[多端协作](sdk/overview.md)** 依赖 Runtime 保存的会话和事件。无论使用本地 App Server 还是 Cloud Agents，都可以在 CLI 发起任务、在 Web Chat 查看进度，再从编辑器继续对话。换终端时打开原服务上的同一会话即可。切换服务时，两边各自保存数据，需要[显式传递选定的上下文](sdk/personal.md)。
