# Agent Client Protocol

`agentrt-acp` 是编辑器启动的本地 stdio 进程。它把 JSON-RPC 请求转换为 Agent SDK 调用。推理由连接的服务调度，关闭编辑器后可以在另一个终端打开同一会话。

1. 先在 CLI 选择服务并登录，用 `agentrt list` 确认身份能访问目标会话。
2. 配置编辑器启动仓库中 `bin/agentrt-acp` 的绝对路径，使用与 CLI 相同的 `AGENTRT_HOME`。服务地址切换后重启 ACP 进程。
3. 用 `session/load` 加载原会话。新建会话会得到不同的 ID。需要审批时由有权限的成员处理。

[编辑器配置](../../docs/zh/sdk/acp.md) · [源码](src/) · [双模式联调](../../tests/runtime/dual-mode.mjs) · [English](../../docs/en/sdk/acp.md)
