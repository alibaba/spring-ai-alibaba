---
title: "核心概念"
description: "区分 Agent 定义、Harness、Worker、会话、任务和工具执行环境。"
---

# 核心概念

要理解 Runtime 如何恢复工作，先区分两件事。用户始终在处理同一个任务，负责执行它的进程却可能换过几次。在[快速开始](quick-start.md)中，服务重启后还能收到原来的审批，就是因为会话和执行进度都保存在进程之外。

## 任务与执行实例

Runtime 收到请求时先保存输入，返回任务回执。执行实例随后主动认领任务、读回进度，运行 Agent 并提交结果。等待审批期间，原任务可以留在存储中，不需要一直占用执行实例。

[查看 Runtime 核心架构](runtime/architecture.md) · [选择框架接入方式](runtime/harnesses.md)

## 谁决定下一步？

- **Agent 定义**描述指令、模型、工具和配置版本。一个定义可以用于多个会话。
- **Harness** 组织上下文、调用模型并解释返回的工具请求。Spring AI 应用、Pi 和 Codex 各有自己的执行方式。
- **Agent Worker** 是承载 Harness 的执行实例。它向 Runtime 认领工作，提交结果。兼容的多个实例可以服务多个 Agent。
- **Durable Runtime** 保存进度并分配执行权。它可内嵌在本地 App Server，也可作为独立服务部署。
- **Hands Worker** 是可选的独立工具执行器。工具也可以直接在应用内运行，或由远程业务服务执行。

## 用户如何找到同一项工作？

一次会话（Session）可以有多个对话分支（Thread）。每次提交的问题在一个分支内对应一项任务（Turn）。一个 Turn 可以包含多次推理和工具调用，在重启前后由不同实例推进。

| 你保存的标识 | 何时使用 |
| --- | --- |
| `sessionId` | 打开原会话，读取历史和当前状态 |
| `requestId` | 响应丢失时查回这次提交的回执 |
| `turnId` | 查询、补充指令或取消这一项任务 |
| `cursor` | 在同一服务和授权范围内继续读事件 |

使用 [Cloud Agents HTTP API](cloud/api.md) 时，`runId` 表示用户看到的逻辑任务。原生 Runtime 的执行尝试有自己的标识，详见[会话与任务](runtime/sessions.md)。
