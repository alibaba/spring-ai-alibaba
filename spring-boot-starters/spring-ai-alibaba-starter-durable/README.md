# 从 Spring AI Alibaba Graph 调用 Durable

当退款任务需要等银行回执或人工审批时，可以用 `DurableAgent` 把服务端的一个定义接成 Graph 节点。每次业务操作对应一个 Turn。父图保存任务引用，执行宿主负责推进 Turn，两个进程都可以重启。

引入 `com.alibaba.cloud.ai:spring-ai-alibaba-starter-durable`。当前开发版使用 SAA `2.1.0.2-SNAPSHOT` 与 AgentScope Java `2.1.0-beta2` 的协议。原生 ReActAgent 和 HarnessAgent 节点见[原生接入指南](../spring-ai-alibaba-starter-agentscope/README.md)。

### 选择运行方式

- HTTP 应用只需 starter。它使用 Spring AI 的 `com.networknt:json-schema-validator:3.0.1`，可继续使用 `StructuredOutputValidationAdvisor`，不引入 AgentScope Runtime。
- 嵌入应用需要 `io.agentscope:agentscope-durable-runtime:2.1.0-beta2`、执行适配器和存储。该版本的 Runtime 依赖 Jackson 2，请在应用中直接声明 `com.networknt:json-schema-validator:2.0.0`，见[示例 POM](../../examples/agentscope/durable/pom.xml)。这与 Spring AI 的结构化输出校验器不兼容。两者都要使用时，请将 beta2 Runtime 部署到独立进程，使用 HTTP 节点。

## 创建节点

```java
var gateway = new DurableHttpGateway(URI.create("https://host.example/v1/user"));
var refund = DurableAgent.builder()
        .name("refund")
        .gateway(gateway)
        .namespace("orders")
        .definition("refund-flow")
        .invocationKey("refundId")
        .outputKey("refundResult")
        .cancelWithParent(true)
        .build();

var saver = FileSystemSaver.builder().targetFolder(Path.of("orders")).build();
var graph = new StateGraph()
        .addNode("refund", refund.asNode())
        .addEdge(StateGraph.START, "refund")
        .addEdge("refund", StateGraph.END)
        .compile(CompileConfig.builder().taskCheckpoints(true)
                .saverConfig(SaverConfig.builder().register(saver).build()).build());
var order = RunnableConfig.builder().threadId("order-42").build();
var output = graph.invokeAndGetOutput(Map.of("input", "order-42", "refundId", "refund-42"), order);
```

HTTP 地址指向用户操作路由。生产环境使用带 `HttpClient`、超时和请求头回调的构造器配置认证。嵌入场景把 `gateway` 换成 `new EmbeddedDurable(runtime)`，也可用 builder 的 `runtime(runtime)`。宿主注册定义并启动 Runtime，节点不会替应用启动或关闭服务。

- `input` 默认读取字符串或 Spring AI 消息的文本。使用 `.input(state -> ...)` 构造符合 Durable Input 的 Jackson 3 JSON，只传递必要的业务字段。输出默认将 Turn 的 JSON 转成普通 Java 值。用 `.output(value -> ...)` 校验业务结构并生成可持久化结果。
- 父图的 `threadId` 要稳定且在租户内唯一。不同租户或工作流定义使用不同的 `namespace`。同一命名空间内按父线程、节点名和逻辑操作计算请求号。每个操作创建独立 Session 并提交到其主 Thread。循环与并行分支应使用包含分支和轮次的业务号。省略 `invocationKey` 时使用 Graph 保存的 task ID。
- 默认 fork 到新线程会创建新操作。若两个线程必须引用同一业务操作，显式提供 `.workflowKey("orderId").invocationKey("refundId")`，并在上游保存两项不可变业务标识。不要跨租户复用。相同身份改变输入会产生冲突。丢失提交回执时用 `order.withResume()` 恢复原 checkpoint，重新从 START 执行可能分配新的 task ID。
- 默认 `refundTask` 通道保存序列化任务引用，使用替换策略。成功时该引用的 `applied` 标志与 `refundResult` 在一次 Graph 更新中写入。需要自定义键时用 `.taskKey(...)`。不要让其他节点或外部输入覆写任务引用。下游通知、扣款等副作用仍需业务幂等键。

## 等待与恢复

短任务可以配置 `.observeFor(Duration.ofMillis(500))`。仅在排队和运行时异步观察，到期后保存引用并暂停。观察超时或断开订阅不会取消子任务。

```java
var wakeup = new DurableWakeup(graph, refund);
// 宿主在提交前将父线程加入可持久查询的业务索引。登记暂停后立即回读一次。
wakeup.check(order);
// 每次启动重新扫描未完结订单。示例只列一笔，生产中提供完整的活跃父线程列表。
var scan = wakeup.watch(scheduler, () -> List.of(order), Duration.ofSeconds(5), errors::accept);
```

收到通知也可调用 `check(order)`。扫描只推进匹配的终态 Turn。针对同一父线程，竞争者可能收到执行占用或过期中断异常，应回读最新 checkpoint。多实例需要共享存储并使用支持跨实例执行租约的 saver。停止观察时取消 `scan`，线程池由调用方管理。

```java
var task = refund.task(graph.getState(order).state()).orElseThrow();
var progress = task.progress(gateway);
var requests = task.interactions(gateway);
// 以下命令按实际等待原因选用。每个命令的 ID 独立，重试时保持不变。
task.respond(gateway, "approve-42", interactionId, BooleanNode.TRUE);
task.signal(gateway, "bank-42", "x.graph.bank", StringNode.valueOf("paid"));
task.pause(gateway, "pause-42");
// 确认已进入 PAUSED 后用最新 revision 继续。
refund.refresh(task).resume(gateway, "resume-42");
```

父图明确取消时，应用可以把原中断传给 `refund.cancelChild(pause, "cancel-42")`。只有声明 `cancelWithParent(true)` 的节点会转发。服务端标记结果未知时先核实外部操作。失败、取消和已转换输入通过 `DurableAgent.TaskFailure` 返回原引用。传输结果未知时，使用原请求号查询或重新提交，不能把未知当作未发生。

使用配套开发版适配器时，如果整张图已由 `SpringAIAlibabaAdapter` 托管，请使用 `DurableGraphTool.node(...)` 与 `DelegationExecutor.isolated(...)` 委派子 Turn。父图的 checkpoint 由外层 Runtime 提交，此时不能再从外部独立唤醒它。

[可运行的订单与退款示例](../../examples/agentscope/durable/README.md)
