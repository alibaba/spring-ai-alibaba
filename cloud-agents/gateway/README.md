# Gateway

[Cloud Agents](../README_zh.md) · [Deployment](../deploy/README.en.md)

## 统一接入

Web、CLI、ACP 和 SDK 使用同一个 Gateway 地址。控制台和资源 API 进入 Control Plane，会话读写、操作及事件订阅直接进入 Agent Service。Gateway 保留用户凭据、请求标识和事件游标。

如果能提交请求但进度成批出现，检查上游负载均衡是否启用了响应缓冲。订阅断开时带上最后处理的事件位置重新建立连接。内部执行接口仅供可信服务使用。

[API](../docs/api-reference.md) · [部署指南](../deploy/README.md)

## Unified endpoint

Web, CLI, ACP and SDK clients use one Gateway URL. Console and resource requests go to Control Plane. Session commands and streams go directly to Agent Service with the caller’s credentials, request identifiers and cursors.

If progress arrives in batches, check response buffering on the upstream load balancer. Reconnect with the last processed event position. Keep execution interfaces private.

[API](../docs/api-reference.en.md) · [Cloud Agents architecture](../README.md)
