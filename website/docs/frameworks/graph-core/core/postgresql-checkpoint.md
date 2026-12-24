---
title: "PostgreSQL 检查点"
description: "在 PostgreSQL 保留会话和审批进度，按需外置大状态。"
---

# PostgreSQL 检查点

如果应用已经使用 PostgreSQL，可以在其中保存对话、审批和长流程的进度，从暂停处继续。已有检查点的应用先完成 [PostgreSQL 迁移](postgresql-checkpoint-migration.md)。

## 配置 Saver

[初始化 schema](postgresql-checkpoint-migration.md#initialize-and-switch)后，应用使用 `CREATE_NONE` 启动。需要一起分叉的父子图，以及 Saver 和正文存储，使用同一个 `DataSource`。各应用实例连接相同的 schema，并使用一致的序列化器和正文命名空间。

```java
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;

var saver = PostgresSaver.builder()
        .datasource(dataSource)
        .createOption(CreateOption.CREATE_NONE)
        .build();
var blobs = new PostgresCheckpointBlobStore(dataSource, "support-workflow");
```

把 `saver` 注册到图就能保存和恢复进度。需要减少大状态的保存开销时，再按[大状态配置](persistence.md#large-state)绑定 `blobs` 并选择键。要采集[恢复和回收指标](postgresql-checkpoint-migration.md#collection-metrics)，构造正文存储时传入应用的 `MeterRegistry`。

## 恢复人工审批和历史流程

- 查询待审批事项使用 `graph.getPendingInterruption(thread)`。并行有多项待审批时，从 `pendingInterruptions()` 选中要处理的一项，用 `RunnableConfig.Builder.addHumanFeedback(...)` 提交该项的反馈。
- 需要从历史版本另开流程时，从 `getStateHistory(thread)` 取出快照，再调用 `forkState(snapshot.config(), edits, null)`，用返回的配置继续。较长的历史可用 `getStateHistoryPage(config, null, pageSize)` 分页查询。
- 临时请求上下文在恢复时由应用提供，例如 `graph.invoke(Map.of("requestContext", recreated), thread.withResume())`。已完成的任务不会为重新生成临时值而再跑。
