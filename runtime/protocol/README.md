# agentrt.v1

[OpenAPI 契约](openapi.json) · [数据结构](schema.json) · [类型与操作](src/index.ts) · [调用示例](../../docs/zh/runtime/protocol.md)

| 接口 | 使用者 | 跨重试保持稳定的信息 |
| --- | --- | --- |
| `session/*` | 客户端或有签名委托的 Agent Service | `sessionId`、`threadId`、请求号、原始输入 |
| `worker/*` | 运行 Harness 的 Agent Worker | 已认领的 Turn、`runId`、`epoch`、修订号和提交号 |
| `execution/*` | 工具执行器与作业回传方 | `executionId`、`iteration`、`receiptId` 与已绑定句柄 |
| `admin/*` | 受限的管理端 | 租户范围、实例或任务标识 |

`GET /v1/session/watch` 使用 SSE。直连 RPC 和 Cloud Agents 的 `/v1/sessions/{id}/requests` 有不同的请求封装。业务应用优先使用 [Agent SDK](../../sdk/agent/README.md)。适配器开发者可按[协议指南](../../docs/zh/runtime/adapter.md)接入。

从仓库根目录执行 `pnpm run build` 后，用 `node tools/runtime/contract.mjs --check` 检查契约。更新类型后用 `node tools/runtime/contract.mjs` 重新生成，再运行 `pnpm test`。
