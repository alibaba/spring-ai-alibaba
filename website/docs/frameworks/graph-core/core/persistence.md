---
title: "检查点与恢复"
description: "续接会话、恢复审批和长流程，并减少保存大状态的开销。"
---

# 检查点与恢复

检查点保存一次执行的状态和下一步。给同一个会话或业务流程使用稳定的 `threadId`，应用就能找回它的进度。

| 业务场景 | 可以怎么做 |
| --- | --- |
| 客服助手要接着上一轮对话 | 用会话 ID 作为 `threadId`。下一轮提交新消息时，图会沿用该会话的状态。 |
| 审批、人工复核或长流程需要等一会儿 | 用持久化 Saver 保存进度。收到结果后，用同一个 `threadId` 从暂停处继续。 |
| 文档或检索结果让每次保存都很慢 | 只外置占空间的键。例如，审批节点只用申请编号和结论时，恢复可跳过整份 PDF 的提取文本。 |

如果正在排查保存或恢复慢，直接看[如何缩小检查点](#large-state)。已有 `2.1.0.0` 检查点的应用，按[升级与迁移指南](checkpoint-rolling-upgrade.md)切换后再启用优化。

## 配置检查点

1. 选一个 Saver。单进程试跑可以用 `MemorySaver`。希望应用重启后还能继续，就用[本机文件或数据库 Saver](#choose-a-saver)，并保留原来的存储。
2. 在编译图时注册 Saver。下面的审批流程在 `review` 节点前暂停。
3. 将业务单号、会话 ID 等稳定标识传给 `RunnableConfig.threadId(...)`。

```java
var saver = SaverConfig.builder().register(MemorySaver.builder().build()).build();
var graph = new StateGraph(() -> Map.of("events", new AppendStrategy()))
        .addNode("review", node_async(state ->
                Map.of("events", List.of(state.value("decision", String.class).orElseThrow()))))
        .addEdge(START, "review")
        .addEdge("review", END)
        .compile(CompileConfig.builder().saverConfig(saver).interruptBefore("review").build());
```

[完整审批示例](https://github.com/alibaba/spring-ai-alibaba/blob/main/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/graph/core/PersistenceExample.java)

## 查询和恢复

```java
var thread = RunnableConfig.builder().threadId("approval-1").build();

graph.stream(Map.of("events", List.of("submitted")), thread).blockLast();
var paused = graph.getState(thread);

var approved = graph.updateState(paused.config(), Map.of("decision", "approved"));
var result = graph.invoke(Map.of(), approved.withResume()).orElseThrow();
```

- **开始下一轮**用 `invoke(inputs, thread)`。图从起点执行，并沿用该线程已有的状态。
- **继续暂停的流程**用 `invoke(inputs, thread.withResume())`。如果审批先更新了状态，就用 `updateState(...)` 返回的配置继续。恢复需要临时值时，在 `inputs` 里重新提供。
- **查看或尝试历史状态**用 `getStateHistory(thread)` 选择快照。如果要保留当前进度并从历史另开一条流程，使用 `forkState(...)`。参见[时光旅行](/docs/frameworks/graph-core/examples/time-travel)。

## 检查点太大，怎么优化 {#large-state}

只需要恢复会话和流程时，配置 Saver 就够了。如果检查点写入或加载变慢，再按使用情况选顶层状态键。Graph Core `2.1.0.1` 提供以下选项，按键开启，默认关闭。业务节点仍用普通的 state API。

| 需要解决的问题 | 配置 |
| --- | --- |
| 同一份文档或检索结果很大，许多步骤用不到它 | 绑定该 Saver 对应的正文存储（BlobStore），用 `externalizeCheckpointKeys("documents")` 外置。恢复时，访问该值才读取正文。 |
| 多轮消息大多是小更新，每次保存整段历史开销大 | 将消息键加入外置配置，再用 `checkpointDeltaKeys("messages")` 保存增量。按消息 ID 更新和删除时使用 `MessageIdStrategy`。 |
| 连接句柄或请求上下文只在当前运行使用 | 用 `untrackedCheckpointKeys("requestContext")` 将它留在运行时。恢复时从输入重新提供或重建。 |

以审批流程为例，用[所选 Saver 的指南](#choose-a-saver)创建 `saver` 和 `blobs`，然后只外置 `documents`。`approvalId` 和 `decision` 继续像普通状态一样保存。

```java
var config = CompileConfig.builder()
        .saverConfig(SaverConfig.builder().register(saver).build())
        .checkpointBlobStore(blobs)
        .externalizeCheckpointKeys("documents")
        .interruptBefore("review")
        .build();
```

整份状态序列化、遍历所有值，或计算依赖旧值的更新时，仍可能读取正文。关闭某个键的增量写入后，保留原 BlobStore、命名空间和历史增量策略，已有流程才能继续恢复。多实例恢复同一批流程时，使用同一存储位置、序列化配置和正文命名空间。临时键不能和外置键重叠，也不能放进需要持久化的 `Send` 输入。

### 按消息 ID 更新和删除

给消息键使用 `MessageIdStrategy`。再次提交相同 ID 的消息会更新原位置，提交 `RemoveMessage` 会删除该消息。下面两种更新分别由节点返回。

```java
var message = UserMessage.builder().text("修改后的内容")
        .metadata(Map.of(MessageIdStrategy.MESSAGE_ID, "message-42"))
        .build();
var replaceUpdate = Map.of("messages", message);
var deleteUpdate = Map.of("messages", new RemoveMessage("message-42"));
```

需要用增量保存消息时，同时外置 `messages` 并配置 `checkpointDeltaKeys("messages")`。关闭增量后，如用过自定义策略，可用 `registerCheckpointDeltaReader(...)` 继续读取旧策略写入的历史。

## 选择 Saver {#choose-a-saver}

| 需求 | 使用指南 |
| --- | --- |
| 多实例应用已有关系型数据库 | [PostgreSQL](postgresql-checkpoint.md)、[MySQL](mysql-checkpoint.md)、[Oracle](oracle-checkpoint.md) |
| 已有 MongoDB 副本集或 Redis 单主 | [MongoDB](mongodb-checkpoint.md)、[Redis](redis-checkpoint.md) |
| 单机运行，需要进程重启后继续 | [FileSystemSaver](local-checkpoint.md) |
| 本地开发或单进程测试 | [MemorySaver](local-checkpoint.md) |

## 保留历史和清理正文 {#retention}

先用 `checkpointsNumRetained(n)` 设置活动历史的保留数量。用 `saver.release(config)` 归档已完成的线程。有明确的归档保留期后，再按期调用 `saver.pruneArchivedThreads(retention, batchSize)`。仍被历史或归档引用的正文会继续保留。

正文回收（GC）默认只观测。用 `blobs.collectGarbage(grace, batchSize)` 查看候选，有需要可以用 `scheduleGarbageCollection(interval, grace, batchSize)` 定时运行。确认保留策略后，可用 `blobs.setDeletionEnabled(true)` 为该命名空间开启删除，设为 `false` 可回到观测模式。[查看监控指标](postgresql-checkpoint-migration.md#collection-metrics)
