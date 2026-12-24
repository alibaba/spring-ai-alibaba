# SDK 选型

**先确定要接入的是会话、框架还是工具。** 各套 SDK 的调用者、凭据和部署位置不同。写一个业务 Agent 时，只需要引入与自己负责的部分对应的包。

| 目标 | 选择 | 代码在哪里运行 |
| --- | --- | --- |
| 在业务应用中创建会话、提交请求、审批和接收事件 | [Agent SDK](agent/README.md)，TypeScript 或 Java | 应用、终端或后端服务 |
| 在 Spring AI 或 AgentScope 里实现 Agent | [框架 Starter](../harnesses/README.md) | 业务 JVM，可同时启动匹配的 Worker |
| 运行受管 Pi、Codex 或委派部分 CLI 任务 | [App Server](../app-server/README.md) 与[现有集成](../docs/zh/runtime/pi-codex.md) | 本地进程、子进程或独立 Worker |
| 适配一种新 Harness，接管模型、工具及检查点 | [Adapter SDK](adapter/README.md) | Agent Worker |
| 在独立环境接收工具请求并返回结果 | [Hands SDK](hands/README.md) | 工具所在网络或设备 |
| 实现直接调用 `agentrt.v1` 的基础组件 | [runtime-ts](agent/runtime-ts/) · [runtime-java](agent/runtime-java/) | SDK 底层、框架集成或运行组件 |

![共享客户端入口与两类会话服务](../docs/assets/modules-zh.svg)

同一个团队可以同时开发 Agent 和接入它的用户界面。前者定义模型、提示词和工具，后者通过 Agent SDK 持有会话 ID。业务界面只需要用户凭据。Worker 令牌和模型密钥留在执行环境。

[中文接入指南](../docs/zh/choose.md) · [English](../docs/en/choose.md)
