---
title: "检查点升级与迁移"
description: "从 2.1.0.0 升级到 2.1.0.1，按检查清单和代码切换检查点写入格式。"
---

# 检查点升级与迁移

从 `2.1.0.0` 升到 `2.1.0.1` 时，先检查 **应用实际连接的 Saver 存储**。如果没有需要保留的检查点，按[Saver 指南](persistence.md#choose-a-saver)初始化新存储。如果有需要保留的旧检查点，从第 1 步开始。`MemorySaver` 的数据仅存在于进程内，无需迁移。

```mermaid
flowchart TD
    Start{"存储中有要保留的旧检查点？"}
    Start -->|无| Fresh["用 2.1.0.1 初始化新存储"]
    Start -->|有| Prepare["1. 备份并准备原存储"]
    Prepare --> Rollout["2. 滚动升级，验证新旧实例能读同一条进度"]
    Rollout --> Gate{"读写实例都已升级，写入任务已排空？"}
    Gate -->|否| Wait["继续兼容期，暂缓切换"]
    Gate -->|是| Cutover["3. 调用 Saver 的切换方法"]
    Cutover --> Verify{"4. 原线程能恢复并继续写入？"}
    Verify -->|是| Live["恢复流量，再按键启用优化"]
    Verify -->|否| Rollback["保持停写，按回退表处理"]
```

## 1. 备份并准备原存储 {#prepare}

**什么时候做**　首个 `2.1.0.1` 实例接收业务流量前。

1. 备份检查点及归档。在演练环境试恢复备份，记录会话的 `threadId`，保留原来的库或目录以及序列化配置。
2. 按你的 Saver 选择下表的动作。关系型数据库使用有 DDL 权限的迁移账号连接原 schema。

| Saver | 在准备期间执行 |
| --- | --- |
| PostgreSQL | 用 `PostgresSaver.builder().datasource(migrationDataSource).createOption(CreateOption.CREATE_IF_NOT_EXISTS).build()` 准备原 schema。参见 [PostgreSQL 示例](#postgresql-example)。 |
| MySQL、Oracle | 用当前 Saver 的 builder 设置 `managedCheckpoints(true)` 和 `createOption(CreateOption.CREATE_IF_NOT_EXISTS)` 后构建。参见 [MySQL](mysql-checkpoint.md) 或 [Oracle](oracle-checkpoint.md) 的权限要求。 |
| MongoDB 副本集、Redis 单主、本地文件 | 备份原存储，给旧历史副本留出空间。准备阶段无需调用切换方法。参见 [MongoDB](mongodb-checkpoint.md)、[Redis](redis-checkpoint.md) 或[本地文件](local-checkpoint.md)。 |

关系型 Saver 准备完成后，业务实例以 `CreateOption.CREATE_NONE` 启动。存量库上的 `CREATE_OR_REPLACE` 会删表。

## 2. 滚动升级并验证混部 {#rollout}

**什么时候做**　备份已验证，且第 1 步的存储准备已完成。

1. 将 Spring AI Alibaba BOM 或直接依赖的 Graph Core 版本改为 `2.1.0.1`。在应用模块执行下面的命令，确认输出含有 `spring-ai-alibaba-graph-core:jar:2.1.0.1`。打包后一次升级一个部署。保留原 Saver、存储位置、序列化配置和图配置，并保持按键优化关闭。

   ```bash
   mvn dependency:tree -Dincludes=com.alibaba.cloud.ai:spring-ai-alibaba-graph-core
   ```

2. 在停止最后一个旧实例之前，选一个演练线程。用新版在原 `threadId` 上写入一次进度，再用旧版读取，确认它能看到刚写入的值。跨实例查询时，可以用新构建的 Saver 来读，或对支持该选项的旧 JDBC 或文件 Saver 配置 `maxCachedThreads(0)`。
3. 继续升级其余读写实例。同一个 `threadId` 在混部期间只交给一个执行方。新旧读写验证失败时，保持当前存储模式并排查。

## 3. 停写并切换 {#cutover}

**以下三项全部满足后再做**

- 所有连接该存储的应用都已运行 `2.1.0.1`，实例清单里已无旧进程。
- 已暂停新请求和定时任务，在途执行、检查点写入、归档和裁剪均已结束。确认旧实例或旧账号无法再次写入。
- 已在停写后留下切换前的可恢复备份，并记下恢复点。

由**一个迁移任务**连接原存储，执行你这一行的 Java 调用。

| Saver | 切换调用 | 调用成功后 |
| --- | --- | --- |
| PostgreSQL | `postgresSaver.activateCheckpointV1Writes();` | 保持业务流量暂停，进入第 4 步。 |
| MySQL、Oracle、MongoDB、Redis、本地文件 | `saver.activateManagedCheckpointWrites();` | 重启新版应用，或重建 Saver 后重新编译图，再进入第 4 步。 |

如果调用报错，保持停写，按对应 Saver 的指南检查存储权限、空间和历史映射后再继续。

## 4. 验收后恢复流量 {#verify}

**什么时候做**　切换方法已成功返回，需要重启的实例也已启动。

1. 用新版和原 `threadId` 恢复一个切换前暂停的流程，确认它完成下一步并保存新进度。
2. 用新建的 Saver 读取这个线程，确认旧历史和刚保存的进度都可读。生产会从历史分叉时，再验证一次历史分叉。
3. 验收通过后恢复流量。需要减少大状态的保存开销时，再选择少量流程试用[按键外置、增量或临时值](persistence.md#large-state)。GC 保持默认的只观测模式，直到确认归档保留策略。

如果启用了大键外置，用一个带 10 MiB 正文的流程做冷恢复测试。重启后恢复到一个不使用大键的节点，正文读取次数和字节数都应为零。再主动读取该键，核对原值。[查看指标](postgresql-checkpoint-migration.md#collection-metrics)

## 示例：迁移一条 PostgreSQL 审批流程 {#postgresql-example}

在演练库复用应用的 `PostgresSaver`，在 `review` 节点前暂停。下面的几个代码块依次放到对应版本的进程中运行。所有进程使用同一个 schema 和序列化配置。示例的 `saver` 是应用使用的 PostgreSQL Saver。`migrationDataSource` 指向同一 schema 的迁移账号。

**1. 在 `2.1.0.0` 上保存待审批流程。** 选择一个没用过的线程 ID，运行下面的图。应用正常运行时，Saver 可使用 `CreateOption.CREATE_NONE`，复用旧应用已经初始化的 schema。

```java
import java.util.Map;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

var graph = new StateGraph(() -> Map.of("status", new ReplaceStrategy()))
        .addNode("review", node_async(state -> Map.of("status", "APPROVED")))
        .addEdge(START, "review")
        .addEdge("review", END)
        .compile(CompileConfig.builder()
                .saverConfig(SaverConfig.builder().register(saver).build())
                .interruptBefore("review")
                .build());
var thread = RunnableConfig.builder().threadId("migration-order-42").build();
```

接着只在旧版实例上创建这条演练流程。

```java
graph.stream(Map.of("status", "PENDING"), thread).blockLast();
```

**2. 准备原 schema，在混部时检查同一条进度。** 用 `2.1.0.1` 的迁移程序运行第一段。然后在新版应用中用同样的方式创建 `graph` 和 `thread`，执行第二段。回到仍在运行的 `2.1.0.0` 进程，用新建的 Saver 查询第三段，预期为 `READY`。

```java
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;

PostgresSaver.builder()
        .datasource(migrationDataSource)
        .createOption(CreateOption.CREATE_IF_NOT_EXISTS)
        .build();
```

```java
// 2.1.0.1 写入一条仍处于暂停状态的进度。
graph.updateState(graph.getState(thread).config(), Map.of("status", "READY"));
```

```java
// 2.1.0.0 读取同一个 threadId，预期打印 READY。
System.out.println(graph.getState(thread).state().value("status").orElseThrow());
```

**3. 确认停写条件后切换。** 满足[第 3 步](#cutover)的检查项后，用 `2.1.0.1` 在同一 schema 执行以下代码。这个示例已在上一步完成建表准备。

```java
var migrationSaver = PostgresSaver.builder()
        .datasource(migrationDataSource)
        .createOption(CreateOption.CREATE_NONE)
        .build();
migrationSaver.activateCheckpointV1Writes();
```

可以用 PostgreSQL 客户端在同一 schema 执行只读检查。这条查询在第 2 步应返回 `true`，切换后应返回 `false`。`psql` 分别显示为 `t` 和 `f`。

```sql
SELECT legacy FROM graph_checkpoint_write_format WHERE singleton;
```

**4. 在新版恢复审批。** 在 `2.1.0.1` 应用中运行以下代码，预期打印 `APPROVED`。按第 4 步验收成功后恢复业务流量。

```java
var result = graph.invoke(Map.of(), thread.withResume()).orElseThrow();
System.out.println(result.value("status").orElseThrow());
```

## 如何回退 {#rollback}

| 当前阶段 | 操作 |
| --- | --- |
| 尚未调用切换方法 | 将应用回退到 `2.1.0.0`，继续连接现有存储。兼容期内保存的进度仍可读取。 |
| 已切换 | 优先回退到支持托管读写的应用构建。必须使用 `2.1.0.0` 时，保持停写，用第 3 步记录的备份恢复旧格式存储，确认恢复点后再接回流量。备份之后产生的进度不在该恢复点内。 |

## 切换原理与适用范围 {#background}

升级依赖和切换存储是两件事。兼容期里，`2.1.0.1` 继续写 `2.1.0.0` 可读的旧格式（裸 state）。显式切换后，新写入才使用托管格式 `checkpoint-v1`。仅升级应用时，可以停在兼容期。要开启按键优化时，再安排切换。

新版可直接读取可识别的旧记录。MongoDB 或 Redis 中失去线程映射的旧归档、旧文件归档以及自定义正文存储，需要按对应 Saver 的文档单独处理。
