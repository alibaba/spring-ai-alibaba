# CLI 任务委派

`@agentrt/harness-tools` · [框架选型](../README.md) · [接入指南](../../docs/zh/runtime/pi-codex.md) · [English](../../docs/en/runtime/pi-codex.md)

从已有助手发起一项由目标 Runtime 管理的任务。Pi 扩展和标准输入输出工具将请求交给会话入口，目标环境需要能够认领该任务的 Worker。

外层对话由原助手保存。要查找委派任务，在原有登录环境运行 `agentrt delegated --token-file "$TOKEN_FILE"`。若希望模型、工具和原生状态都按步骤接管，请选择受管 [Pi](../pi/README.md) 或 [Codex](../codex/README.md)。
