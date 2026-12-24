# Codex Harness

`@agentrt/codex` · [框架选型](../README.md) · [接入指南](../../docs/zh/runtime/codex.md) · [English](../../docs/en/runtime/codex.md)

App Server 监管独立 Worker，Worker 通过标准输入输出访问 `codex app-server`。客户端只连接 Agent Runtime 的会话入口。

准备支持动态工具的 Codex CLI、支持 Responses API 的模型和已有项目目录。

```sh
agentrt doctor --harness codex
agentrt server --harness codex --mode subprocess --workspace ./project
```

接管使用 `thread/resume` 打开原生 Thread。保留受管路径、工作区和兼容的 CLI。并行工具按调用 ID 回填，即使名称和参数相同也要逐一匹配。对于原有终端里的对话，可通过[委派工具](../delegation/README.md)发起单独的任务。
