# Harness Adapter SDK

Adapter 把框架的原生状态转换成 Runtime 可以提交、查证和恢复的步骤。它运行在 Agent Worker 里。使用现成框架时先检查[已有适配](../../harnesses/README.md)。

| 阶段 | 适配器的责任 | 中断后如何处理 |
| --- | --- | --- |
| 认领 | 声明 Harness、状态版本、模型路由，读取任务和检查点 | 无法读取旧格式时不接管 |
| 模型调用 | 先提交准备好的输入，再调用模型并记录完整决定 | 复用已提交决定，未完成的尝试受重试预算约束 |
| 工具调用 | 在实际执行前记录调用标识、参数和审批要求 | 按调用 ID 复用结果，不确定的副作用先查证 |
| 继续推理 | 将多个结果按原调用顺序写回框架消息 | 从持久检查点重新构造循环 |
| 结束 | 携带原租约和修订号提交 | 丢失响应时复用提交号。失去租约后停止提交 |

[TypeScript](typescript/src/index.ts) 提供 `AgentWorker` 与处理器契约，[Java](java/) 用于 JVM 集成。可恢复业务步骤也可通过 [Durable Program](../../docs/zh/runtime/programs.md) 显式声明。框架无法提供相应步骤边界时，只能承诺外层委派任务的恢复。

[接入示例](../../docs/zh/runtime/adapter.md) · [执行协议](../../runtime/protocol/README.md) · [English](../../docs/en/runtime/adapter.md)
