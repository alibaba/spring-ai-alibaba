# 在 Spring AI Alibaba Graph 中使用 AgentScope 2.x

`AgentScopeAgent` 将 AgentScope Java 的 `ReActAgent` 和 `HarnessAgent` 接入 SAA 的 `BaseAgent`。同一个实例可以独立调用，也可以通过 `asNode()` 加到手写 Graph，或作为 `SequentialAgent` 和 `AgentScopeRoutingAgent` 的子节点。

## 选择依赖

starter 默认使用 AgentScope **2.0.5**。要使用 **2.1.0-beta2**，在应用中直接声明同版本的 `agentscope-core`、Harness 和模型扩展。只使用 ReActAgent 时可以省略 Harness。下例使用本仓库的 SAA 快照。

```xml
<properties>
    <agentscope.version>2.0.5</agentscope.version>
</properties>
<dependencies>
    <dependency>
        <groupId>com.alibaba.cloud.ai</groupId>
        <artifactId>spring-ai-alibaba-starter-agentscope</artifactId>
        <version>2.1.0.2-SNAPSHOT</version>
    </dependency>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-core</artifactId>
        <version>${agentscope.version}</version>
    </dependency>
    <dependency>
        <groupId>io.agentscope</groupId>
        <artifactId>agentscope-harness</artifactId>
        <version>${agentscope.version}</version>
    </dependency>
</dependencies>
```

使用 DashScope 时，AgentScope 模型来自 `io.agentscope:agentscope-extensions-model-dashscope`，类名为 `io.agentscope.extensions.model.dashscope.DashScopeChatModel`。Spring AI 销售节点还需要相应的 Spring AI 模型实现。完整依赖见 [handoff 示例](../../examples/agentscope/handoffs/pom.xml)。

**混用两套工具时注意 Schema 依赖。** AgentScope 这两个版本依赖 victools 4.38，Spring AI 2.1 的自动工具 Schema 生成器使用 5.0。两者有同名且二进制不兼容的类。示例采用 AgentScope 所需的版本，在 Spring AI 侧使用显式 `ToolDefinition.inputSchema(...)` 和 `StateAwareToolCallback`，以便工具读写 Graph 状态。参见 [TransferToSupportTool](../../examples/agentscope/handoffs/src/main/java/com/alibaba/cloud/ai/examples/multiagents/agentscope/tools/TransferToSupportTool.java)。这两个已发布版本同时使用双方自动生成器时仍有冲突。开发版适配器的共存测试见[独立示例](../../examples/agentscope/durable/README.md)，需要额外安装配套的 AgentScope 开发包。

## 从订单分类到退款审核

下面的 `react` 和 `harness` 为应用已构建的原生 Agent。第一个节点只把意图写入 `intent`，第二个节点接收渲染后的任务，将最终 JSON 转为业务对象。可运行的[离线示例](../../examples/graphengineering/src/main/java/com/alibaba/cloud/ai/examples/graphengineering/AgentScopeRefundGraphExample.java)包含模型、依赖及资源关闭方式。

```java
record Decision(String orderId, boolean eligible) {}

var classify = AgentScopeAgent.from(react).name("classify")
        .inputKey("request").outputKey("intent").outputType(String.class)
        .publishMessages(false).build();
var review = AgentScopeAgent.from(harness).name("review")
        .includeContents(false).instruction("Review {intent} for {orderId} with status {status}")
        .outputKey("decision").outputType(Decision.class).build();

var graph = new StateGraph("refund", () -> Map.of("messages", new MessageIdStrategy(),
        "intent", KeyStrategy.REPLACE, "decision", KeyStrategy.REPLACE));
graph.addNode("classify", classify.asNode()).addNode("review", review.asNode())
        .addEdge(START, "classify").addEdge("classify", "review").addEdge("review", END);
var config = RunnableConfig.builder().threadId("alice:order-42").addMetadata("userId", "alice").build();
var state = graph.compile().invoke(Map.of("request", "Can I get a refund?",
        "orderId", "order-42", "status", "returned"), config).orElseThrow();
Decision decision = state.value("decision", Decision.class).orElseThrow();
```

`from(agent)` 借用实例，由宿主关闭原生 Agent。`fromBuilder(ReActAgent.builder()...)` 在构建包装器时创建一个实例，应用结束时关闭包装器。调用期间不改写共享 builder。独立调用时，`call` 返回最终 `AssistantMessage`，`invoke` 返回 Graph 状态，`stream` 和 `streamEvents` 可消费流式输出。

## 选择输入和输出

| 选项 | 行为 |
| --- | --- |
| 默认输入 | 从 `messages` 读取历史。无历史和指令时使用 `input`。关闭历史时，优先使用指令，缺少指令时选最近一条用户消息或 `input` |
| `inputKey` 或 `inputMapper` | 显式选择本轮输入，取代默认历史选择。`inputKey` 接受字符串、Spring AI 消息及其列表。`inputMapper` 将状态快照映射成消息列表 |
| `instruction` | 使用状态中的字段渲染模板，可引用列表和消息。指令仅用于本次推理，不写回消息历史 |
| `outputKey` | 默认为最终助手消息的业务副本。用 `outputType(String.class)` 取文本，用业务类读取结构化数据或解析 JSON，也可以通过 `outputMapper` 自定义转换和业务校验。类型转换失败时节点失败 |
| `publishMessages` | 默认追加本轮回复。关闭时必须指定独立的 `outputKey`，适合私有分类、审核等中间步骤 |
| `returnReasoningContents` | 打开后追加本轮中间工具请求和结果。工具调用 ID 需要配对。输入历史不会再次写回 |

父图的 `messages` 使用 `MessageIdStrategy` 或追加策略，业务输出通常用 `KeyStrategy.REPLACE`。单独的 `outputKey` 应避开 `messages`。两侧按顺序转换文本、推理、工具调用与结果，以及图片、音频和视频的 URL 或字节数据。损坏的参数和不支持的媒体会导致显式错误。

## 由谁保存历史

- **Graph 管理，默认。** 每次运行创建独立的 AgentScope 会话，结束时清理本次状态缓存和临时状态存储。外层图需要连续对话时，用独立的 `threadId` 和 checkpoint saver，只提交本轮新增输入。独立调用没有隐式的 Graph 历史。
- **AgentScope 管理。** 设置 `agentManagedHistory(true)`，在原生 Agent 上配置 `stateStore`。也可在 `fromBuilder` 后使用 `session(AgentStateStore)`。提供可信的 `userId` 元数据和稳定的 `threadId`。两个版本都使用 `AgentScopeAgent.sessionId(threadId, namespace)` 定位会话，2.1 使用该会话下的主线程。默认命名空间是节点名，跨图复用同名节点时用 `sessionNamespace("orders/refund/review")` 指定稳定路径。通常只传当前任务。若使用自定义映射，需自行控制历史范围。
- **身份缺失。** 未提供用户或会话标识时，原生节点按单次调用隔离。显式配置的 `defaultSessionId` 可以代替缺失的 `threadId`。父图使用默认 saver 时，匿名请求仍可能共用父图检查点。独立请求可以使用空的 `SaverConfig` 禁用父图存储，或为每次请求分配唯一线程。需要持久化的父图应使用租户和用户隔离的线程标识，同一线程上的写入要串行。
- **工作区。** Harness 的文件、长期记忆和 2.1 的 journal 由原生存储管理。对话状态的清理不会删除工作区文件。按业务配置文件系统隔离范围和保留策略。

## 工具更新、路由和中断

工具参数可直接声明 Spring AI 的 `ToolContext`。通过 `ToolContextHelper.getState` 和 `getConfig` 读取状态快照及运行配置。用 `getStateForUpdate` 暂存更新，下一轮工具用 `AgentScopeToolState.staged(context)` 读取已结束轮次的更新。一个工具不能通过修改快照改变父图。节点成功后一次性提交增量，失败、取消或暂停时不提交工具更新。工具执行的外部副作用需要业务自行保证幂等。

同一轮工具各有独立写入区。同键写入默认报错，可以声明满足交换律和结合律的合并函数，例如 `.toolReducer("count", (a, b) -> (int) a + (int) b)`。工具不能覆盖 `messages`、当前节点的 `outputKey` 和内部路由字段。

`AgentScopeRoutingAgent` 要求每个分支有唯一业务输出键。默认使用 `<agentName>_input` 作为分支任务，合并只读本轮选中的分支。配置 `fallbackAgent` 后，决策重试耗尽时将原问题交给该分支。若分支设置了自定义输入映射，请在映射中显式读取对应子问题。

节点只订阅一次原生事件流。如果模型只提供已解析的工具参数，节点会从原生会话中按调用 ID 取回参数，在发布工具结果之前发送模型完成事件。模型提供参数增量时，节点在模型调用结束时直接发送完成事件。正常完成需要唯一的 `AgentResultEvent`，2.1 还会检查 `AgentRun.outcome()`。等待审批、工具挂起和宿主暂停会产生 `InterruptionMetadata`，可以通过 `invokeAndGetOutput` 检查。取消只作用于当前运行。跨进程恢复、自动唤醒及外部操作的恰好一次执行不在原生节点的保证范围内。

## 从 1.x 迁移

移除 `Builder.memory(...)`，把旧的 `Session` 替换为 `AgentStateStore`。旧地址通常为 `threadId_agentName`，与 2.x 新地址不同。迁移前确认旧会话归属，将旧记录通过兼容存储提供给 `LegacyStateLoader`，再将消息和工具组写到对应用户的新地址。旧 `planNotebook_state` 需要单独转换和核对。框架不会自动认领旧匿名会话或改写原数据。可参考[迁移及会话测试](src/test/java/com/alibaba/cloud/ai/agent/agentscope/AgentScopeNativeTest.java)。
