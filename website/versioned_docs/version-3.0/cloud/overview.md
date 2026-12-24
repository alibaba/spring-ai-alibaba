---
title: "Cloud Agents 概览"
description: "用固定的 Pi 托管多个业务 Agent，管理版本、资源、权限和会话，并了解平台故障时的行为。"
---

# Cloud Agents 概览

**Cloud Agents 是基于 [Durable Runtime](../runtime/architecture.md) 的可自部署托管平台。** Runtime 负责保存会话、调度任务和恢复执行。Cloud Agents 在此基础上管理谁能使用 Agent、会话绑定哪个发布版本，以及可以使用哪些模型、工具和工作区。

平台统一运行 Pi 1.10.0。团队通过配置指令、模型、Skill 和 MCP 服务发布各自的 Agent。多个 Agent 可共用同一组 Pi Worker，每次执行都按所属会话的版本和授权加载资源。

| 你要做的事 | 从这里开始 |
| --- | --- |
| 第一次使用已有平台 | [登录、初始化个人 Agent 并提交请求](quick-start.md) |
| 为团队配置一个 Agent | [定义与版本](agents.md) · [工作区与 Skill](workspace.md) · [记忆](memory.md) · [成员权限](collaboration.md) |
| 运营一个平台 | [自部署](deployment.md) · [模型与工具验证、升级和回滚](operations.md) |
| 在自己的应用里使用托管服务 | [会话 HTTP API](api.md) · [客户端 SDK](../sdk/overview.md) |

首次发布时，先检查[模型和工具环境](tools.md)，再创建会话核对绑定。运营团队可以按[会话与授权](sessions.md)排查用户访问或执行许可问题。

## 一个入口，两类请求

![Gateway 分别路由资源和会话请求，Agent Service 向独立 Runtime 委托任务，Worker 认领工作](/img/docs-3.0/cloud-zh.svg)

**管理资源时**，Gateway 把请求送到 Control Plane。管理员通过 Console 管理身份、模型连接、环境和访问策略，开发者发布 Agent 与工作区版本。RocketMQ 将变更通知送到执行侧。

**使用会话时**，Gateway 直接把请求送到 Agent Service。它校验用户权限，解析会话绑定，为任务签发执行授权。Runtime 保存请求、进度和等待条件。匹配的 Pi Worker 认领 Turn，调用模型，工具由获授权的环境执行。客户端可以断开，稍后再通过同一入口[订阅进展](../sdk/events.md)。

用户从[会话接口](api.md)接收进展。平台内部通过 [RocketMQ](../runtime/dispatch.md) 通知执行器。两条路径可以分别扩容，客户端连接数与 Pi 副本数无需一一对应。

## 谁决定执行什么？

- **平台运营者**选择受管内核与版本、配置模型路由、部署 Pi 和工具执行器。扩容时增加相同版本的副本。
- **Agent 发布者**选择业务配置。新会话使用选定的发布版本，已经开始的会话保留原版本。工具的实际访问仍受当前授权约束。
- **会话用户**可查看进度、审批或取消操作。在符合条件的个人会话中，用户还可以分别选择[推理和工具的位置](devices.md)。

## 什么时候需要自建 Runtime？

希望把自己的 Spring AI 应用、AgentScope JVM 或 Codex 当作推理内核时，可以[直接接入 Agent Runtime](../runtime/harnesses.md)。若只需要在自己的网络里运行工具，可保留云端 Pi，按工具接入授权环境。需要从不同终端访问一个已发布的 Agent 时，使用 [多端接入与协作](../sdk/overview.md)。
