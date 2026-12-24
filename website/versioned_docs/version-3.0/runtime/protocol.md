---
title: "Runtime API 与 Worker 协议"
description: "按会话、Agent Worker 和工具执行器区分直连接口、身份与恢复标识。"
---

# Runtime API 与 Worker 协议

本页适用于直接访问独立 Runtime 的集成。使用 Cloud Agents 时，应用通过 Gateway 调用[平台会话 API](../cloud/api.md)。在两种部署间复用会话操作时，优先使用[客户端 SDK](../sdk/reference.md)。

## 会话接口

直连请求使用 Bearer 用户令牌。下面的例子在一个已创建的会话里提交文本，再按原请求号查回回执。将 `SESSION_ID` 替换为当前会话 ID，`AGENTRT_URL` 指向 App Server 或 Runtime 的会话入口。

```bash
session_call() {
  curl --fail-with-body "$AGENTRT_URL/v1/session/$1" \
    -H "Authorization: Bearer $AGENTRT_TOKEN" \
    -H "Content-Type: application/json" --data "$2"
}
session_call submit "{\"version\":\"agentrt.v1\",\"data\":{\"sessionId\":\"$SESSION_ID\",\"requestId\":\"check-01\",\"input\":\"Hello\"}}"
session_call receipt "{\"version\":\"agentrt.v1\",\"data\":{\"sessionId\":\"$SESSION_ID\",\"requestId\":\"check-01\"}}"
```

一次新请求使用新的 `requestId`。重试同一提交时保持标识和输入不变。`POST /v1/session/snapshot` 返回视图，`GET /v1/session/watch` 通过 SSE 提供后续事件。订阅参数包括 `sessionId` 和可选的 `threadId`、`cursor`、`preview`。`POST /v1/session/control` 使用操作自己的请求号，以及目标 `turnId` 和 `action`。

## Agent Worker 与工具执行器

下表路径均以 `/v1/` 开头，使用 POST。执行凭据只交给对应的受信进程。

| 调用方 | 路径 | 需要保留的标识 |
| --- | --- | --- |
| Agent Worker | `worker/claim` | 声明 `harness`、`stateVersion`，取得原任务、执行轮次和修订号 |
| Agent Worker | `worker/renew`、`worker/commit` | 会话、Thread、Turn、`runId`、`epoch`、`revision`。提交另带 `commitId` 和 `kind` |
| Hands | `execution/claim`、`execution/renew`、`execution/observe` | 按 `executionId` 和 `iteration` 推进。上报时带状态和 `receiptId` |
| 异步工具回调 | `execution/complete` | 原执行号、作业 `handle`、状态和 `receiptId` |

框架开发者可通过 [Harness Adapter](adapter.md) 处理认领和提交。实现其他语言的 Worker 时，以所部署源码的 `runtime/protocol/openapi.json` 为准，参见[协议定义](https://github.com/alibaba/spring-ai-alibaba/blob/feat/durable-runtime-standalone/runtime/protocol/openapi.json)。

## 续读、实例登记和诊断

| 路径 | 调用方 | 作用 |
| --- | --- | --- |
| `session/snapshot`、`session/history` | 客户端 | 快照支持 `windowSize`。从 `historyCursor` 向前读消息，沿 `cursor` 订阅事件 |
| `worker/presence`、`execution/presence` | Agent Worker、Hands | 登记实例和容量。实例心跳与任务租约分别维护 |
| `worker/confirmSignal` | 当前 Agent Worker | 确认收到定向控制，客户端通过事件观察实际效果 |
| `admin/diagnostics` | 具备管理权限的运维服务 | 按会话与任务定位等待原因、认领实例和模型尝试 |

以上路径使用 `POST /v1/` 前缀。直连 SSE 的恢复规则见[多副本订阅](subscriptions.md)，消息派发规则见[任务认领](dispatch.md)。
