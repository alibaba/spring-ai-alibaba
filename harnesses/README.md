# 接入 Agent 框架与 Harness

选择接入方式时，先看谁拥有推理循环，再确认框架能在哪些步骤提交状态。适配器在执行侧运行，调用方通过会话接口访问这个 Agent。

| 选择 | 从哪里接入 | Worker 在哪里 | 可恢复范围 |
| --- | --- | --- | --- |
| Spring AI | [Starter](spring-ai-starter/README.md) · [适配器](spring-ai/README.md) | 业务 JVM 或独立 JVM | 选定 ChatClient 的受管模型、工具步骤和消息 |
| AgentScope Java | [Starter](agentscope-starter/README.md) · [适配器](agentscope/README.md) | 运行原生 Agent 的 JVM | 通过 DurableScopeAgent 重建原生上下文及工具结果 |
| [TypeScript](typescript/README.md) | App Server 或自建 Worker | 进程内或 Node.js 子进程 | 已提交的决策、工具调用和显式保存的状态 |
| [Pi](pi/README.md) | `agentrt server --harness pi` | 本机或平台提供的 Pi Worker | 原生消息、工具、压缩摘要和已固定的资源 |
| [Codex](codex/README.md) | `agentrt server --harness codex` | 受监管的独立进程 | 通过原生 Thread 恢复，依赖可用的 Codex 状态与工作区 |
| [外部 CLI 委派](delegation/README.md) | Pi 扩展或 Codex MCP | 原 CLI 保留外层对话 | 仅委派给 Runtime 的任务 |

## 框架开发与业务开发的分工

Spring AI 应用选择 ChatClient Bean 和工具，Starter 负责提交并可在本 JVM 启动 Worker。只提交请求时，将执行凭据留给另外部署的匹配实例。使用受管 Pi 或 Codex 时，App Server 可以负责启动进程。两条路径都由 Runtime 分配执行权，应用无需连接具体 Worker 地址。

[工作区组件](workspace/README.md) 处理工具可访问的文件环境。切换实例时检查工作区是否仍存在，尤其是依赖原生 Thread 或文件索引的任务。

[Spring AI](../docs/zh/runtime/spring-ai.md) · [AgentScope](../docs/zh/runtime/agentscope.md) · [Pi](../docs/zh/runtime/pi.md) · [Codex](../docs/zh/runtime/codex.md) · [新框架适配](../sdk/adapter/README.md) · [English](../docs/en/runtime/harnesses.md)
