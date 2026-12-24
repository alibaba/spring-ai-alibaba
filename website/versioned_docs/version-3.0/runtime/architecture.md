---
title: "Durable Runtime 核心架构"
sidebar_label: "核心架构"
description: "区分 Durable Session、Durable Execution、Harness 和两类 Worker 的职责。"
---

# Durable Runtime 核心架构

Runtime 把接收请求和执行任务分开。客户端向会话接口提交输入，拿到持久化的回执后就可以离开。承载框架或 Harness 的 Agent Worker 从执行接口认领任务，调用模型、使用工具，并把进度提交给 Runtime。

[会话事件](event-log.md) · [调度与接管](scheduling.md) · [恢复边界](recovery.md) · [协议参考](protocol.md)

![会话、执行、Agent Worker、工具和存储的组件关系](/img/docs-3.0/runtime-zh.svg)

## 内核中的两项职责

**[Durable Session](sessions.md)** 面向客户端。它管理会话、请求回执、同一 Thread 的排队顺序、可见历史、控制命令和事件游标。查询快照时，用户看到已提交的状态。

**[Durable Execution](scheduling.md)** 面向执行器。它决定哪些 Turn 可以继续，分配有时限的执行权，记录模型和工具步骤，登记审批、计时器及回调。旧实例失去执行权后，迟到的写入会被拒绝。

两者共享持久存储。App Server 把两项职责装进同一进程。共享部署可以拆开扩容，但必须指向同一个执行库。

[订阅与长会话](subscriptions.md) · [派发与认领](dispatch.md)

## 谁在运行 Agent

1. 应用受理用户输入。直连时 SDK 调用 Session 接口。托管时 Gateway 把请求转给 Agent Service，由它校验权限、解析绑定并提交。
2. Agent Worker 按租户、Harness、状态版本和模型路由认领 Turn。没有可用 Worker 时，已受理的请求保持排队。部署系统负责提供实例。
3. Worker 内的 Harness 组织上下文、调用模型、决定工具和参数。Adapter 把可恢复步骤和结果交给 Runtime。
4. 等待外部结果时，Worker 可释放执行资源。结果提交后，兼容实例读回检查点，按调用标识回填结果，继续原 Turn。

## 谁来启动 Worker？

| 运行方式 | 谁提供实例 | 应用连接哪里 |
| --- | --- | --- |
| [Java 原生集成](java-starters.md) | Starter 可在业务 JVM 内启动 Worker，随应用一起部署 | 应用内的提交端和执行端分别连接 Runtime |
| [本地 App Server](app-server.md) | 服务内嵌 Pi 或 TypeScript，也可监管 Codex 或 Java 子进程 | 客户端只连接 App Server |
| [自部署 Runtime](deployment.md) | 团队部署所选框架的 Worker，可为多个 Agent 运行多个同构副本 | 客户端连接会话接口，Worker 连接执行接口 |
| [Cloud Agents](../cloud/overview.md) | 平台提供同版本的 Pi 副本，按授权调用云端工具或个人设备 | 用户和 SDK 统一访问 Gateway |

Runtime 负责把执行权授予匹配的实例。任务排队时先检查实例是否在线，再核对租户、Harness、状态版本和模型路由。增加客户端连接数不会增加执行容量。

## 框架、托管平台和客户端如何使用内核

- **[接入框架](harnesses.md)** 时，先确定模型决策、工具调用和业务状态在哪一步提交。对接新框架时，由 [Harness Adapter](adapter.md) 把这些记录还原为框架能继续使用的上下文。
- **[Cloud Agents](../cloud/overview.md)** 在受理任务前校验访问权限、绑定 Agent 版本和工作区。任务进入 Runtime 后，平台托管的 Pi Worker 通过同一套执行机制接手。
- **[多端协作](../sdk/overview.md)** 通过会话接口读取快照、恢复事件订阅和提交控制指令。另一个终端可以继续处理原任务，无需连接正在执行的 Worker。
