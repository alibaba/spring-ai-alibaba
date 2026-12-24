# Cloud Agents（Managed Agents）

[统一客户端](../README.md#客户端与-sdk) 通过 Gateway 接入。访问 `/chat.html` 可使用与本地 App Server 相同的 Web Chat，`/personal` 提供平台专有的个人和团队功能。

Cloud Agents 管理业务 Agent 的发布、资源、授权和会话。平台统一运行 Pi，多个同构副本通过 Durable Runtime 认领任务。发布者配置模型、指令、Skill、工具和权限，无需部署或选择 Harness。

[Gateway](gateway/) 为所有客户端提供统一入口。控制台、管理 API 和 Webhook 由 Control Plane 处理，`/v1/sessions` 及其子路径（含 SSE）由 Gateway 直接路由到 Agent Service。前端源码在 [control-plane/console/](control-plane/console/)，构建产物由同一个 Go 服务托管。应用可以通过 [Java SDK](../sdk/agent/java/README_zh.md) 或 [TypeScript SDK](../sdk/agent/typescript/) 接入。

Agent Service 负责创建和管理会话、执行 Turn、推送事件。版本和授权已下发时，登录仍有效的所有者可以在控制面停机期间创建首个会话。管理索引通过 RocketMQ 异步更新。详见[会话管理与故障边界](docs/durable-reconstruction.md)。

[控制台](http://127.0.0.1:18080/)和 [Personal Agent](http://127.0.0.1:18080/personal) 共用一个前端、一个部署包和登录状态。旧链接 `/personal.html` 仍可打开。

- [架构与支持边界](docs/durable-reconstruction.md)
- [API 入门](docs/api-quickstart.md)
- [API 参考](docs/api-reference.md)
- [部署](deploy/README.md)

Agent Service 的 `platform` 包处理平台业务，`execution.remote` 负责签名调用 Runtime 和转换执行结果。Agent Worker 运行受管 Pi，Tool Worker 认领并执行工具。RocketMQ 传递权限、资源和会话索引变更。

## 包名与升级

Java 模块的 Maven 组名和包名前缀为 `io.ma.managed`，控制台和 DSH 插件使用 `@ma` 作为 npm 作用域。已有 Java 客户端需要更新依赖坐标和 import 后重新构建。使用 JFR 采集耗时的应用请同步更新事件过滤器，事件名为 `io.ma.ManagedStage` 和 `io.ma.GatewaySessionRoute`。

可选的 Kubernetes Operator 使用 `managed.ma.internal/v1alpha1`。切换 API 组前，请先导出现有自定义资源，并安排资源引用、标签和终结器的迁移。安装新 CRD 不会自动迁移已有资源，验证迁移结果前请保留原 CRD。
