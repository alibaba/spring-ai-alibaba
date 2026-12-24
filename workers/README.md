# Workers

[Runtime](../runtime/README.md) 保存任务和执行权。Worker 提供实际的计算资源。在生产环境中，由部署平台拉起并维持进程。业务代码提交请求时无需查找 Worker 地址。

| 组件 | 消费什么 | 提交什么 |
| --- | --- | --- |
| [Agent Worker](agent/README.md) | 按租户、Harness、状态版本和模型路由匹配的 Turn | 模型输入、决策、工具请求、检查点和最终输出 |
| [独立 Hands](hands/README.md) | 与工作区、工具和目标匹配的调用 | 工具进度、结果或无法确认的状态 |
| [平台 Hands](../cloud-agents/tool-worker/README.md) | 授权后的云端工具命令和取消信号 | 运行记录、异步完成回执和查证结果 |
| [RocketMQ Relay](rocketmq-relay/README.md) | 可选的通用 outbox 提示 | 发布提示并通知等待者。Cloud Agents 的派发由 Runtime 内置模块负责 |

![不同执行环境中的工具与状态回传](../docs/assets/tools-zh.svg)

**扩容时按瓶颈增加实例。** 认领排队先查匹配条件、容量和排空状态。等待审批或查证工具结果的任务需要对应事件触发。更换实例前，确认它能访问原工作区、执行记录和检查点。

[调度机制](../docs/zh/runtime/dispatch.md) · [实例管理](../docs/zh/cloud/operations.md) · [English](../docs/en/runtime/scheduling.md)
