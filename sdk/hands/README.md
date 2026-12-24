# Hands SDK

用 Hands SDK 把工具部署到能够访问目标资源的环境。Runtime 保存工具调用及等待条件，Hands 校验执行权限、操作真实资源，并保留可以查证的记录。

![工具放置与结果交回](../../docs/assets/tools-zh.svg)

- [TypeScript](typescript/src/index.ts) 的 `HandsWorker` 管理认领、执行记录和结果上报。工具实现按需要提供 `run`、`recover` 和 `cancel`。
- [Java](java/) 用于 JVM 执行器。[平台 Tool Worker](../../cloud-agents/tool-worker/README.md) 还集成独立的授权核验和消息订阅。
- [MCP 适配](mcp/) 连接具体工具服务。能否恢复一次写入取决于工具能否按原调用查证或安全重试。

按 `executionId` 关联一次逻辑调用，按 `iteration` 区分执行尝试，重发同一回执时复用 `receiptId`。如果只有远端作业句柄，记录句柄后再等待完成。后续实例必须能够读取此前的执行记录。

[独立执行器](../../workers/hands/README.md) · [工具开发指南](../../docs/zh/runtime/integration-tools.md) · [English](../../docs/en/runtime/tools.md)
