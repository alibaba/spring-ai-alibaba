# Cloud Agents（Managed Agents）

[English](README.md) · [自部署](deploy/README.md) · [创建托管会话](../docs/zh/cloud/quick-start.md) · [API 参考](docs/api-reference.md)

**Cloud Agents 在 Durable Runtime 之上提供可自部署的 Agent 托管平台。** 团队发布指令、模型、Skill、MCP 和工作区版本。平台负责 Pi 运行环境、身份、授权和治理。多个业务 Agent 可以共用相同版本的 Pi 副本。

![控制面、会话数据面与执行环境](../docs/assets/cloud-zh.svg)

## 一次请求经过哪些组件

| 入口 | 处理方 | 状态归属 |
| --- | --- | --- |
| Console、资源 API 和 Webhook | [Gateway](gateway/README.md) → [Control Plane](control-plane/README.md) | 租户、资源、发布版本、策略和管理索引 |
| `/v1/sessions`、操作与 SSE | Gateway → [Agent Service](agent-service/README.md) | 会话目录、发布绑定、访问检查与接口投影 |
| 已授权的推理和等待 | Agent Service → [Runtime](../runtime/README.md) ← [Pi Worker](../workers/agent/README.md) | 执行库保存 Turn、检查点、等待条件和结果。Pi 负责推理 |
| 工具调用 | Runtime ↔ [Tool Worker](tool-worker/README.md) | Runtime 记录调用与结果，执行侧保留工具运行记录 |

用户只配置 Gateway 地址。Web Chat 位于 `/chat.html`，个人和团队工作台位于 `/personal`，均由 [Console](control-plane/console/README.md) 所在的 Go 服务托管。程序调用可使用 [Java](../sdk/agent/java/README_zh.md) 或 [TypeScript](../sdk/agent/typescript/README.md)。

## 派发和恢复

![Runtime 与 Pi、Hands 直接连接 RocketMQ](../docs/assets/dispatch-zh.svg)

普通 Topic 向空闲的 Pi 分配可运行任务。LiteTopic 按实例投递控制、按执行 ID 关联工具命令与结果。派发逻辑内置于 Runtime，Worker 收到消息后仍要认领和校验。权限与配置变更使用另一组独立 Topic。详见 [RocketMQ 拓扑](docs/cloud-rocketmq.md)。

用户访问和任务执行分别授权。控制面暂时不可用时，已具备绑定、配置和有效执行许可的任务可以继续。需要控制面资源的步骤保留等待状态。新登录、发布和部分管理操作需要控制面恢复。管理索引可能滞后，实时进度从会话接口读取。参见[授权和故障边界](docs/durable-reconstruction.md)。

[会话窗口与事件续读](docs/events-and-streaming.md) · [共享会话与审批](../docs/zh/cloud/collaboration.md) · [设备与执行位置](../docs/zh/cloud/devices.md) · [运行诊断](../docs/zh/cloud/operations.md)

## 包名与升级

Java 模块的 Maven 组名和包名前缀为 `io.ma.managed`，控制台和 DSH 插件使用 `@ma` 作为 npm 作用域。已有 Java 客户端需要更新依赖坐标和 import 后重新构建。使用 JFR 采集耗时的应用请同步更新事件过滤器，事件名为 `io.ma.ManagedStage` 和 `io.ma.GatewaySessionRoute`。

可选的 Kubernetes Operator 使用 `managed.ma.internal/v1alpha1`。切换 API 组前，请先导出现有自定义资源，并安排资源引用、标签和终结器的迁移。安装新 CRD 不会自动迁移已有资源，验证迁移结果前请保留原 CRD。
