# Tool Worker

[Cloud Agents](../README_zh.md) · [Deployment](../deploy/README.en.md)

## 独立执行工具

平台的 Java Hands 实现。通过 RocketMQ 接收工具命令与取消信号，先按执行 ID 查证已有记录，再向 Agent Service 校验授权并在绑定环境运行工具。工具进展和结果回到 Runtime，之后由持有当前租约的 Pi 实例继续推理。

排查超时先核对执行记录与远端状态。取消请求、消息重投或 Agent 重启都不能证明外部操作没有发生。自建执行器可参考 [Hands SDK](../../sdk/hands/README.md)。

[RocketMQ](../docs/cloud-rocketmq.md) · [部署指南](../deploy/README.md)

## Isolated tool execution

The Java Hands implementation receives tool commands and cancellations through RocketMQ. It checks existing records by execution ID and verifies access with Agent Service before running a tool in the bound environment. Runtime records progress and results for the current Pi lease holder.

On timeout, inspect the execution record and the external operation. Redelivery, cancellation and Agent restarts do not establish whether a side effect took place. See the [Hands SDK](../../sdk/hands/README.md) for custom executors.

[RocketMQ](../docs/cloud-rocketmq.en.md) · [Cloud Agents architecture](../README.md)
