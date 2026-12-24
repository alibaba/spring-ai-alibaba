# Runtime Server

`@agentrt/server` 把 [Core](../core/README.md) 暴露为 HTTP 和 SSE 服务。可由 [App Server](../../app-server/README.md) 内嵌，也可按[部署指南](../../docs/zh/runtime/deployment.md)独立运行。

| `AGENTRT_MODE` | 对外职责 | 典型调用者 |
| --- | --- | --- |
| `all` | 合并会话接口、执行接口与后台调度 | 单机或同构集群 |
| `session` | 受理任务、会话操作、快照、历史和订阅 | 直连应用、平台 Agent Service |
| `worker` | 任务认领、续租、提交、到期处理与运维接口 | Agent Worker、Hands 与管理员 |

拆分模式需要连接同一个 PostgreSQL 库。执行接口所在进程不会自动运行推理。通过 [Worker](../../workers/README.md) 提供执行容量。

![跨副本读取与通知](../../docs/assets/subscriptions-zh.svg)

- [host.ts](src/host.ts) 组装存储、运行模式和后台循环。[server.ts](src/server.ts) 处理入站协议、身份、事件流和连接关闭。
- [subscriptions.ts](src/subscriptions.ts) 合并同一位置的在途读取。[previews.ts](src/previews.ts) 只保留有界预览。查看[续读与背压](../../docs/zh/runtime/subscriptions.md)。
- [dispatch.ts](src/dispatch.ts) 负责云端消息派发。[observability.ts](src/observability.ts) 汇总指标与追踪。管理员可以在内部接口访问 `/ops`、`/metrics` 和诊断 API，详见[运行维护](../../docs/zh/cloud/operations.md)。

从仓库根目录构建后，使用 `AGENTRT_CONFIG` 指向服务配置，`DATABASE_URL` 指向执行库，再运行 `node runtime/server/dist/index.js`。就绪检查使用 `GET /readyz`。配置示例见[共享部署](../../deploy/runtime/README.md)。
