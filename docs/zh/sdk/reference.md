---
title: "会话 API 对照"
description: "按操作查找 TypeScript、Java 和 CLI 接口，辨别本地和平台能力边界。"
---

# 会话 API 对照

## 选择 SDK

| 需要做什么 | TypeScript 包 | Java Maven 坐标 |
| --- | --- | --- |
| 在应用中创建会话、提交任务和跟踪进度 | [`@agentrt/agent-sdk`](typescript.md) | [`com.alibaba.agentrt:agent-sdk`](java.md) |
| 为新框架实现 [Harness Adapter](../runtime/adapter.md) | `@agentrt/adapter-sdk` | `com.alibaba.agentrt:adapter-sdk` |
| 在独立环境中[执行工具](../runtime/tools.md) | `@agentrt/hands-sdk` | `com.alibaba.agentrt:hands-sdk` |
| 直接对接 [Runtime 协议](../runtime/protocol.md) | `@agentrt/runtime-sdk` | `com.alibaba.agentrt:runtime-sdk` |

应用只需引入会话 SDK 即可访问本地 App Server 和 Cloud Agents。

## 会话操作

下表中 `client` 对应 TypeScript 的 `AgentClient` 和 Java 的 `AgentConnection`。其余方法在已打开的会话上调用。参数 `req` 是一次操作的稳定请求号，`turn` 是服务受理时分配的任务 ID，`item` 是具体审批项的 ID。

| 操作 | TypeScript | Java | CLI |
| --- | --- | --- | --- |
| 创建 | `client.createSession({ agentId, title })` | `client.createSession(agentId, title)` | `new` |
| 打开 | `client.open(id)` | `client.open(id)` | `open` |
| 提交 | `submit(input, { requestId: req })` | `submit(req, input)` | `send --request` |
| 回执 | `receipt(req)` | `findTurn(req)` | `receipt` |
| 状态 | `snapshot()` | `snapshot()` | `status` |
| 进度 | `watch({ cursor })` | `events(cursor, limit)` | `watch --cursor` |
| 追加指令 | `steer(turn, text)` | `steer(req, turn, text)` | `steer` |
| 审批 | `approve(turn, item, true)` | `approve(req, turn, item, true)` | `approve` |
| 取消 | `cancel(turn)` | `cancel(req, turn)` | `cancel` |

[长会话与断线续读](events.md)说明如何一起保存视图和游标。TypeScript 使用 `watch({ fromSnapshot: true, windowSize: 40, includeMessages: true })` 打开近期会话，CLI 使用 `agentrt status --window 40`。

## 选择扩展能力

本地 TypeScript 客户端可以传入 `threadId`，按指定 Thread 读写。托管会话的通用接口只接受主线程 `main`，子任务由平台的 [任务接口](../cloud/tasks.md) 管理。团队会话与设备绑定需要 Cloud Agents。

通用接口中的 `editor` 映射到平台的 `contributor`。平台原生回执里的 `runId` 在 TypeScript 通用接口中映射为 `turnId`。直接请求 [Cloud API](../cloud/api.md) 时保留平台字段。

## 查找位置与迁移接口

| 需求 | TypeScript 会话接口 | CLI |
| --- | --- | --- |
| 定位原会话 | `reference()` | `reference` |
| 保存订阅位置 | `follow(name, store, receive)` | `follow NAME` |
| 查看可选设备和限制 | `placement()` | `placement` |
| 将后续指定工具交给配对设备 | `configurePlacement(view, patch, requestId)` | `placement tool NAME DEVICE_ID` 预览后确认 |
| 把已完成内容交给另一服务 | `exportContext(options)` 后由目标客户端调用 `importSession` | `transfer export`、`transfer inspect`、`transfer import` |

配置设备需要符合条件的云端私有会话。提交时可携带 `expectedPlacementRevision`，防止按过期目标提交。若版本发生变化，先读回配置并重新确认。见[执行位置](../cloud/devices.md)和[上下文迁移](personal.md)。
