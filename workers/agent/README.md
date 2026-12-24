# Agent Worker

Agent Worker 在已授权的执行环境内运行 Harness。一个实例可以处理多个兼容 Agent 的任务。模型连接、工作区与可用工具来自当前 Agent 绑定。

## 谁来启动

- 本机调试使用 [App Server](../../app-server/README.md)。它可内嵌 TypeScript 或 Pi，也能监管子进程。
- 自建服务可独立部署 [Node.js 入口](src/index.ts)、[Spring AI Worker](spring-ai/) 或 [AgentScope Worker](agentscope/)。Java Starter 也能直接在应用中运行 Worker。
- Cloud Agents 在平台侧启动同构 Pi 副本。[消息适配](src/rocketmq.ts) 在 Pi 进程内运行，模型密钥保留在执行侧。

## 一次认领

[运行逻辑](src/harness.ts) 装配匹配的 Adapter。Worker 有空闲槽位时向 Runtime 认领 Turn，读取当前检查点，以 `runId` 和 `epoch` 续租。模型决定、工具调用与结果分步提交。等待外部输入时释放执行资源，醒来时可由其他兼容实例接手。

独立启动 Node.js 入口前，配置 `AGENTRT_URL`、Worker 专用的 `AGENTRT_TOKEN`、`AGENTRT_HARNESS` 和模型连接。`AGENTRT_CONCURRENCY` 控制本地并发。使用 `AGENTRT_DISPATCH=rocketmq` 时单个进程只配置一种 Harness。完整启动条件参见[运行指南](../../runtime/README.md#worker-部署与-harness)和[云端配置](../../cloud-agents/docs/cloud-rocketmq.md)。

实例 ID 用于控制信号寻址。任何执行提交仍需要有效租约和修订号。扩容或更换实例后，用相同 Turn 的认领记录检查实际接管者。
