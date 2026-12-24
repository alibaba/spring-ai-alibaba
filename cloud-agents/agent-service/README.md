# Agent Service

[Cloud Agents](../README_zh.md) · [Deployment](../deploy/README.en.md)

## 平台会话数据面

接收 Gateway 转来的会话请求，检查用户访问权限，维护会话目录、成员和发布绑定。服务向独立 Runtime 提交任务，将执行状态映射为平台回执、消息与 SSE 事件。Pi Worker 直接向 Runtime 认领 Turn 并运行 Harness。

用户访问授权与任务执行授权分别校验。控制面中断时，已有绑定和有效许可覆盖的步骤可以继续。缺少资源或需要重新授权时，先检查等待原因和配置同步状态。客户端可用原请求 ID 查询受理结果。

[事件 / Events](../docs/events-and-streaming.md) · [部署指南](../deploy/README.md)

## Session data plane

This service checks access on session requests from Gateway and maintains membership, the session directory and release bindings. It submits work to Runtime and projects receipts, messages and SSE events. Pi Workers claim Turns from Runtime and run the Harness.

Access and execution grants are checked separately. Work with valid grants and resolved resources can continue during a control-plane outage. Inspect wait reasons and configuration updates when authorization or resources are missing. Look up acceptance by the original request ID.

[事件 / Events](../docs/events-and-streaming.en.md) · [Cloud Agents architecture](../README.md)
