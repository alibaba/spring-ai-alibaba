# 用具名步骤编写可恢复的 Agent

当一次请求需要执行多项操作、等待外部结果、再调用模型时，可以把它写成一个函数。Java 使用 `DurableProgram.define`，TypeScript 使用 `defineProgram`。每项操作使用稳定的步骤名。Runtime 负责持久保存调用和结果，运行中的代码可以释放执行权。接手的 Worker 从函数开头重建局部变量，遇到已经完成的步骤就读回原来的结果。

## 发布定义并绑定 Worker

下面的示例要求服务端已经发布相同的 Agent 定义。`lookup` 是由应用回调完成的业务 Activity，应用通过已有的回调接口交回结果。模型在 Agent Worker 内运行，使用当前应用的模型连接。

```json
{
  "id": "review",
  "version": "v1",
  "harness": "review-program",
  "stateVersion": "1",
  "model": "qwen4-max",
  "instructions": "根据提供的材料撰写简洁的审阅意见。",
  "tools": [
    {
      "name": "lookup",
      "description": "按编号取得审阅材料",
      "route": "callback",
      "activity": true,
      "schema": {
        "type": "object",
        "properties": { "id": { "type": "string" } },
        "required": ["id"]
      }
    }
  ]
}
```

Worker 认领时带上 `agentId`、`definitionVersion`、`harness` 和 `stateVersion`。服务端先按租户、Worker 权限、队列和模型路由等条件筛选。可以在 Worker 凭据中配置 `agentIds`，限制允许接手的 Agent。认领请求中的 `agentId` 只能缩小范围。为自定义程序使用专有的 Harness 名称或队列，避免不带 Agent 过滤条件的通用 Worker 领取这些任务。

## Spring Boot

配置 `agentrt.durable.endpoint`、`agentrt.durable.worker-token` 和应用的 `ChatModel`。Starter 按 `DurableAgent` Bean 分别启动 Worker。同一应用可以同时提供多个 Agent 或同一 Agent 的多个版本。没有声明这些 Bean 时，Starter 沿用通用 Spring AI Worker。仅连接平台 API 的客户端使用独立的访问令牌。

```java
@Bean
DurableAgent<ObjectNode> review(SpringAiAdapter adapter) {
    return DurableProgram.define("review", "v1", "review-program", "1", ctx -> {
        ctx.publish(Wire.object().put("op", "add").put("path", "/phase").put("value", "review"));
        var material = ctx.activity("load", "lookup", Wire.object().put("id", ctx.input()));
        if (material.failed()) return "材料获取失败";
        var consent = ctx.await("consent", "continue", 300_000L);
        if (!consent.path("value").asBoolean()) return "未收到继续处理的确认";
        ctx.state().put("lastReviewed", ctx.input());
        var reply = ctx.generate("summarize", material.result().toString());
        return reply.decision().path("text").asText();
    }, adapter);
}
```

## TypeScript

`definition` 与服务端发布的内容一致，`adapter` 是实现模型及本地工具步骤的 Harness 适配器。使用 `yield*` 让 SDK 在遇到新步骤时把执行权交还给 Runtime。

```ts
import { AgentWorker, defineProgram } from "@agentrt/adapter-sdk";

const agent = defineProgram({
  definition,
  adapter,
  decode: saved => ({ lastReviewed: String(saved.lastReviewed ?? "") }),
  *run(ctx) {
    ctx.publish({ op: "add", path: "/phase", value: "review" });
    const material = yield* ctx.activity("load", "lookup", { id: ctx.input });
    if (material.failed) return "材料获取失败";
    const consent = yield* ctx.wait("consent", "continue", 300_000);
    if (consent.value !== true) return "未收到继续处理的确认";
    ctx.state.lastReviewed = ctx.input;
    const reply = yield* ctx.generate("summarize", JSON.stringify(material.result));
    return reply.decision.text;
  },
});

await new AgentWorker(endpoint, workerToken, definition.harness,
  definition.stateVersion, agent.handle).run(signal);
```

## 步骤和恢复边界

| 操作 | 执行与恢复 |
| --- | --- |
| `generate` / `infer` | 前者使用定义中的系统指令和显式提示词。后者由自定义适配器解释结构化输入。完整决策和已执行的工具结果一起返回。模型发起的调用仍走 Runtime 的工具授权和审批。 |
| `tool` / `activity` | 按定义中的绑定派发，Activity 需要 `activity: true`。检查 `failed` 后再使用结果。副作用不确定时仍需按执行号查询或人工确认。 |
| `parallel` | 同时登记一组工具，按声明顺序返回结果。同名同参的两次调用拥有不同的调用号。 |
| `delegate` | 需要 `delegate` 路由。父任务等待子任务结果，后台和独立运行遵循相应的授权策略。 |
| `wait` / `await` | 使用信号名匹配已提交的输入，超时后返回 `timeout: true`。Java 的无限期等待将第三个参数设为 `null`。业务信号独立于工具审批。 |
| `sleep` | 使用 Runtime 时钟，延迟从提交时开始。收到同名信号不会提前结束定时器。 |

- 步骤名在一个 Turn 中唯一。循环可以用稳定的业务编号或迭代序号组成名称。普通业务状态保存在 `state` 中。重放从本次 Turn 的初始业务状态开始，每个步骤只看到当时收到的追加指令。
- 处理函数会重复进入。所有网络、文件、数据库写入都应放在受控调用内。避免在重放代码中直接读取当前时间、随机数或可变的外部状态。不要在 Java 的异常处理或 `finally` 中执行外部操作。
- 旧步骤的名称、次序、参数或公开进度补丁不一致时，SDK 将任务挂起并标记为 `program_changed`。让匹配原定义的程序上线后再恢复。修改程序逻辑时发布新版本，保留旧版本供存量会话使用。
- 等待、模型和工具批次都受 `maxSteps` 限制。程序需要自行处理结果，工具不能设置 `returnDirect`。大量原始数据宜通过不可变引用传递。需要保留原生 AgentLoop 时使用[适配器接口](compatibility.md)。

## 订阅业务进度

客户端在[会话快照](../zh/sdk/events.md)上建立视图，再应用增量。业务状态版本用于检查状态变更是否连续，事件游标用于断线续读。两者与 Worker 内部的具名步骤记录分别保存。

程序中的 `ctx.state`（Java 使用 `ctx.state()`）保留私有业务数据。`ctx.publish` 只提交允许当前会话成员查看的字段。补丁和下一次具名操作或最终结果一起提交。恢复时 SDK 校验已经提交的补丁并跳过发布。在相同位置改动补丁会得到 `program_changed`。若持久化的操作记录缺失或校验失败，Runtime 挂起当前 Turn 并报告 `program_history_invalid`。修复历史后方可恢复。

```ts
for await (const { version, value } of session.watchState("main", { signal })) {
  renderProgress(value, version);
}
```

两个 TypeScript SDK 都支持这段调用。订阅先读取所在 Thread 的公开状态，再按版本应用补丁。版本跳跃时重新读取有权访问的快照。显式恢复会生成新版本，其他终端可以跟随同一事件流更新。创建分支时公开状态的初值取自源检查点，此后版本号独立递增。
