# Runtime Core

[内核总览](../README.md) · [故障恢复](../../docs/zh/runtime/recovery.md) · [English](../../docs/en/runtime/architecture.md)

`@agentrt/core` 维护会话和任务状态。它接收带身份的命令，依赖存储事务。HTTP 连接、消息发布、模型调用和工具进程由宿主或 Worker 管理。

![Durable Session 和 Durable Execution](../../docs/assets/runtime-zh.svg)

## 从请求到恢复

| 要查的问题 | 代码入口 | 需要保持的约束 |
| --- | --- | --- |
| 请求是否已受理 | [session](src/session/index.ts) · [commands](src/execution/commands.ts) | 会话内的请求身份、回执和任务一致。重复请求不能另建任务 |
| 哪个实例可以执行 | [scheduler](src/execution/scheduler.ts) · [worker](src/execution/worker.ts) | 同一 Thread 按顺序推进，租约过期后旧实例无法提交 |
| 模型与工具已完成到哪一步 | [commit](src/execution/commit.ts) · [hands](src/execution/hands.ts) | 复用已提交结果。回执不明的外部写入先查证 |
| 等待时谁唤醒任务 | [deadlines](src/execution/deadlines.ts) · [dispatch](src/execution/dispatch.ts) | 保存等待与到期条件，网络派发由服务层在事务外完成 |
| 新客户端如何加入 | [snapshot](src/session/snapshot.ts) · [events](src/session/events.ts) · [history](src/session/history.ts) | 快照和事件位置对应同一读取视图，消息历史有独立游标 |

[DurableRuntime](src/index.ts) 是服务调用入口。需要保存业务字段时，按[可恢复程序](../../docs/zh/runtime/programs.md)显式提交。执行检查点、对话历史和面向客户端的公开状态有不同的读取权限。
