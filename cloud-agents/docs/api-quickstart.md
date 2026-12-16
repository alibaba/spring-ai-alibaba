# Session API quickstart

先通过控制面配置 Agent、环境和模型绑定，再用 `POST /v1/sessions` 创建 Session。将 `BASE_URL` 指向 Gateway 的公开地址（本机默认 `http://127.0.0.1:18080`），使用平台签发的 token 和 scope headers。

将 `AGENT_ID`、`TENANT` 和 `NAMESPACE` 设为已发布的 Agent 及其所在租户和命名空间。以下请求使用默认资源绑定。响应丢失时沿用原创建幂等键，另开会话时换一个键。

```sh
curl --fail-with-body "$BASE_URL/v1/sessions" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H "X-Managed-Agents-Tenant: $TENANT" \
  -H "X-Managed-Agents-Namespace: $NAMESPACE" \
  -H 'Idempotency-Key: create-001' \
  --data "{\"agent\":\"$AGENT_ID\"}"
```

将返回的 `id` 设为 `SESSION_ID`。此时会话已创建。接下来提交第一个 Turn 并订阅事件。

```sh
curl --fail-with-body "$BASE_URL/v1/sessions/$SESSION_ID/requests" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: hello-001' \
  --data '{"operation":"submit","payload":{"input":"Hello"}}'

curl --no-buffer --fail-with-body \
  "$BASE_URL/v1/sessions/$SESSION_ID/events/stream" \
  -H "Authorization: Bearer $TOKEN"
```

`submit` 返回 `requestId` 和 `runId`，只表示已接纳；使用 `run` 读取 SUCCEEDED/FAILED/CANCELLED 等状态和结构化 output。SSE frame 的 id 是 opaque cursor，data 是 Durable Event；sequence 是十进制字符串。不能把旧 Turn 游标或原生日志 position 当作公开事件 cursor。

归档拒绝新工作，删除先取消再清理 Sandbox，保留账本证据。确认审批只能回答当前待处理 interaction；已有确认回执可幂等重试。恢复要求空闲且定义版本相同；checkpoint 不撤销外部副作用。文件资源可独立管理，当前不支持在用户消息中通过 file_id 自动注入上传文件。

[API](api-reference.md) · [Architecture](durable-reconstruction.md)
