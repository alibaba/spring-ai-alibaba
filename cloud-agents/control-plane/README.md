# Control Plane

[Cloud Agents](../README_zh.md) · [Deployment](../deploy/README.en.md)

## 资源、发布与治理

Go 服务托管 [Console](console/README.md)，管理组织、空间、用户、Agent 版本、模型、工具、记忆和工作区配置。公开监听器接收资源请求，私有监听器处理服务间调用。

发布后，Agent Service 按版本解析会话所用资源。平台通过 RocketMQ 分发配置和授权变更，异步维护管理索引。排查运行中的任务时，以 Agent Service 的会话视图为准。

[架构 / Architecture](../docs/durable-reconstruction.md) · [部署指南](../deploy/README.md)

## Resources, releases and policy

The Go service hosts the [Console](console/README.md) and manages organizations, spaces, identities, Agent releases, models, tools, memory and workspace configuration. Public and private listeners separate client and service calls.

Agent Service resolves resources against a published version. RocketMQ carries policy and configuration changes. The management index updates asynchronously. Inspect active work through the session API.

[架构 / Architecture](../docs/durable-reconstruction.en.md) · [Cloud Agents architecture](../README.md)
