---
title: "会话 HTTP API"
description: "通过 Gateway 创建会话、提交 Turn、查询回执、控制执行并使用 SSE 续读事件。"
---

# 会话 HTTP API

直接对接 Gateway 时，先取得平台签发的令牌和资源所在的租户、命名空间。以下 Bash 片段假定已经选择[可用的 Agent 版本](agents.md)。托管接口使用 `runId` 标识一次 Turn。

## 创建会话并提交请求

```bash
BASE_URL=http://127.0.0.1:18080
headers=(
  -H "Authorization: Bearer $TOKEN"
  -H "X-Managed-Agents-Tenant: $TENANT"
  -H "X-Managed-Agents-Namespace: $NAMESPACE"
  -H 'Content-Type: application/json'
)
curl --fail-with-body "$BASE_URL/v1/sessions" "${headers[@]}" \
  -H 'Idempotency-Key: create-001' --data "{\"agent\":\"$AGENT_ID\"}"
```

将响应中的 `id` 赋给 `SESSION_ID`。创建会话和提交任务分别使用独立的幂等键。示例固定值只用于第一次操作及其重试。

```bash
SESSION_URL="$BASE_URL/v1/sessions/$SESSION_ID"
curl --fail-with-body "$SESSION_URL/requests" "${headers[@]}" \
  -H 'Idempotency-Key: task-001' \
  --data '{"operation":"submit","payload":{"input":"Hello"}}'
curl --fail-with-body "$SESSION_URL" "${headers[@]}"
```

提交返回的 `requestId` 和 `runId` 表示请求已受理。响应丢失时查询 `receipt`。重新提交时沿用原键与原内容。

## 控制同一任务

向 `POST /v1/sessions/{id}/requests` 发送 `operation` 和 `payload`，每个独立写操作分配新的 `Idempotency-Key`。

| `operation` | `payload` | 用途 |
| --- | --- | --- |
| `receipt` | `requestId` | 查受理回执 |
| `run` / `interactions` | `runId` | 查状态或待处理项 |
| `steer` | `runId`, `input` | 给当前任务追加指令 |
| `respond` | `runId`, `interactionId`, `response` | 审批传布尔值，手动工具按约定传 JSON |
| `cancel` | `runId` | 请求取消，随后确认最终状态 |

## 加载列表和会话首屏

复用前面的地址和认证头。列表页只取摘要，打开某个会话时再读取窗口快照。

```bash
curl --fail-with-body "$BASE_URL/v1/sessions?summary=true&limit=100" "${headers[@]}"
curl --fail-with-body "$SESSION_URL?windowSize=40" "${headers[@]}"
```

列表按 `nextCursor` 继续请求 `after`。权限过滤可能让一页少于 100 条，判断是否结束要看游标。快照中的 `cursor` 用于下面的事件订阅。

## 订阅与续读

从快照读取 `snapshot.cursor` 赋给 `CURSOR`，或使用上次成功处理的 SSE 事件 ID。首次从头订阅可省略 `Last-Event-ID`。

```bash
curl -N --fail-with-body "$SESSION_URL/events/stream" "${headers[@]}" \
  -H "Last-Event-ID: $CURSOR"
```

分页读取使用 `GET /v1/sessions/{id}/events?cursor=...&limit=100`。`sequence` 是十进制字符串，`cursor` 原样保存。事件、历史消息和会话列表各有独立的游标。详细规则见[事件流](../sdk/events.md)和[平台接口参考](https://github.com/alibaba/spring-ai-alibaba/blob/feat/durable-runtime-standalone/cloud-agents/docs/api-reference.md)。
