---
title: "可恢复程序与业务状态"
description: "用具名步骤组合模型、工具、信号和等待，区分业务状态与公开进度。"
---

# 可恢复程序与业务状态

如果业务要求先获取材料、等待确认、最后生成摘要，可以直接把顺序写成程序。每个需要跨进程保留的动作都有稳定名称。再次进入处理函数时，SDK 用已记录的结果走过已完成的步骤。

## 编排一个 Turn

以下是 Worker 中的程序片段。`definition` 必须声明允许的 `lookup` 工具并设置 `activity: true`。`adapter` 执行模型和本地工具步骤。用 [AgentWorker](adapter.md) 注册返回的 `agent.handle`。

```ts
import { defineProgram } from "@agentrt/adapter-sdk";

const agent = defineProgram({
  definition, adapter,
  decode: saved => ({ reviewed: String(saved.reviewed ?? "") }),
  *run(ctx) {
    const source = yield* ctx.activity("load", "lookup", { id: ctx.input });
    if (source.failed) return "Lookup failed";
    ctx.publish({ op: "add", path: "/phase", value: "review" });
    const consent = yield* ctx.wait("review", "accepted", 300_000);
    if (consent.timeout || consent.value !== true) return "Review incomplete";
    ctx.state.reviewed = ctx.input;
    const result = yield* ctx.generate("summary", JSON.stringify(source.result));
    return result.decision.text;
  },
});
```

`review` 是步骤名，`accepted` 是唤醒它的业务信号。工具审批是另一套交互。若要延迟到固定时间再继续，使用 `sleep`。需要同时执行多个工具时，`parallel` 按声明顺序交还结果。

## 保存哪一类状态

- `ctx.state` 保存程序恢复需要的私有业务字段，例如已审核的材料编号。把外部资源的稳定引用存下来，避免序列化网络连接、临时令牌或整个对象。
- `ctx.publish` 只公开允许成员看到的字段。补丁随下一项操作或最终结果提交。前端可以据此绘制进度，无需解析模型文本。

## 修改运行中的程序

同一 Turn 中步骤名应唯一且稳定。不要在重放路径直接执行网络写入、读取随机数或依赖当前时间。历史步骤的名字、次序、输入或公开补丁不匹配时，`program_changed` 会阻止任务继续。恢复与原定义匹配的 Worker，再为新会话发布新版本。
