# TypeScript Harness

`@agentrt/ts-worker` · [框架选型](../README.md) · [接入指南](../../docs/zh/runtime/adapter.md) · [English](../../docs/en/runtime/adapter.md)

[adapter.ts](src/adapter.ts) 将模型请求、工具调用和结果接入执行协议。[index.ts](src/index.ts) 还提供独立 Worker 启动入口，匹配 `typescript` 和状态版本 `1`。

本地体验使用 [App Server](../../app-server/README.md)。自建 Worker 使用执行凭据连接 Runtime，并配置模型和工具实现。启用 `AGENTRT_MODEL_PROXY=true` 后由 Runtime 的模型入口接收请求。重启时凭同一份执行记录判断下一步。
