---
title: "开发 Harness Adapter"
description: "通过 Worker 认领任务，保存推理输入并按调用标识回填工具结果。"
---

# 开发 Harness Adapter

Adapter 是连接框架与执行协议的代码。已有 Java 框架可用[原生 Starter](java-starters.md)，调用已部署的 Agent 使用[会话 SDK](../sdk/overview.md)。要让框架在另一实例恢复推理，Adapter 必须能导出和重建框架状态，并控制工具真正执行的时机。

## 从一个可认领的处理器开始

以下片段使用 `@agentrt/adapter-sdk`。先在服务端登记相同的 Agent 定义，并给 Worker 授予对应的 Harness 权限。`endpoint`、`workerToken` 和 `signal` 由宿主提供。

```ts
import { AgentWorker, defineAgent } from "@agentrt/adapter-sdk";

const definition = {
  id: "counter", version: "1", harness: "counter",
  stateVersion: "1", instructions: "", tools: [],
};

const agent = defineAgent({
  definition,
  decode: saved => ({ count: Number(saved.count ?? 0) }),
  ready(ctx) {
    ctx.state.count += 1;
    return ctx.complete(String(ctx.state.count));
  },
});

const worker = new AgentWorker(
  endpoint, workerToken, definition.harness, definition.stateVersion, agent.handle,
);
await worker.run(signal);
```

`decode` 从上次提交的检查点构造状态。`complete` 把更新后的状态和最终输出交给执行层。这个处理器可以先验证绑定和接管，再替换为真实 Harness。

## 把原生循环分成可提交的步骤

| 处理阶段 | Adapter 负责 | 恢复依据 |
| --- | --- | --- |
| `ready` | 重建消息，读取本轮输入和补充指令，用 `ctx.infer` 提交模型输入 | 检查点与该步骤使用的上下文 |
| `model` | 把完整响应转换为文本与调用列表，用 `ctx.respond` 提交 | 该次请求的已保存输入 |
| `tools` | 只执行已获准的本地调用，传递 `executionId` | 原调用标识与已确认的结果 |
| `apply` | 按原调用 ID 把 `ctx.outcomes` 放回原生消息，再用 `ctx.apply()` 确认 | 尚未确认的结果 ID |

如果框架的默认工具分发器已经执行了动作，事后观察到事件也无法补上执行前的审批。接入时先替换自动执行路径，再用两个同名同参的并行调用测试回填，确认它们不会相互覆盖。

## 执行权与版本

`AgentWorker` 负责认领、续租和带版本提交。收到取消信号后停止产生新副作用。发布不兼容的状态格式时更新 `stateVersion`，为未完成的旧任务保留匹配的 Worker。实现其他语言时可对照[执行协议](https://github.com/alibaba/spring-ai-alibaba/blob/feat/durable-runtime-standalone/runtime/protocol/openapi.json)。
