# 多端接入与协作

三个入口共用 [Agent SDK](../sdk/agent/README.md)。用户可以在一个终端提交，换到浏览器审批，再从编辑器查看结果。重新打开原服务、原会话，各端即可接着工作。

![CLI、Web Chat、ACP 和应用共享会话入口](../docs/assets/modules-zh.svg)

| 入口 | 如何连接 | 适合的交互 |
| --- | --- | --- |
| [CLI](cli/README.md) | `agentrt connect local` 或 `agentrt connect cloud --url "$GATEWAY"` | 提交、跟踪、查询、自动化 |
| [Web Chat](web/README.md) | 打开 App Server 首页或 Gateway 的 `/chat.html` | 查看进度、翻阅历史、协作与审批 |
| [ACP](acp/README.md) | 在编辑器里启动 `agentrt-acp`，读取选中的连接 | 从编辑器加入原会话 |

**换客户端**时使用同一会话 ID。**换执行位置**时，在符合条件的私有会话中分别设置推理和工具位置。**换服务**时，源服务仍持有原任务，只能将审阅过的上下文导入新的目标会话。

[入门](../docs/zh/sdk/quick-start.md) · [成员权限](../docs/zh/cloud/collaboration.md) · [个人设备](../docs/zh/cloud/devices.md) · [迁移边界](../docs/zh/sdk/personal.md) · [English](../docs/en/sdk/overview.md)
