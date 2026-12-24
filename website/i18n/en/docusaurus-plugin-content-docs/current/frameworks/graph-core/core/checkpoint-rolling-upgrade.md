---
title: "Checkpoint upgrade and migration"
description: "Use a checklist and code to switch checkpoint writes when upgrading from 2.1.0.0 to 2.1.0.1."
---

# Checkpoint upgrade and migration

When upgrading from `2.1.0.0` to `2.1.0.1`, check **the saver storage your application actually uses**. If you have no checkpoints to keep, initialize a new store using the [saver guide](persistence.md#choose-a-saver). If you need to keep old checkpoints, start at step 1. A `MemorySaver` holds data in the running process and requires no migration.

```mermaid
flowchart TD
    Start{"Existing checkpoints to keep?"}
    Start -->|No| Fresh["Initialize a fresh store with 2.1.0.1"]
    Start -->|Yes| Prepare["1. Back up and prepare the existing store"]
    Prepare --> Rollout["2. Roll out 2.1.0.1 and check mixed-version reads"]
    Rollout --> Gate{"All instances upgraded and writes drained?"}
    Gate -->|No| Wait["Stay in compatibility mode"]
    Gate -->|Yes| Cutover["3. Call the saver's cutover method"]
    Cutover --> Verify{"Can the original thread resume and save?"}
    Verify -->|Yes| Live["Restore traffic, then enable options by key"]
    Verify -->|No| Rollback["Keep writes paused and follow the rollback table"]
```

## 1. Back up and prepare the existing store {#prepare}

**When**　Before the first `2.1.0.1` instance receives traffic.

1. Back up checkpoints and archives. Test restoring the backup in a staging environment, note the conversation's `threadId`, and keep the original database or directory and serializer.
2. Choose the action for your saver. For relational databases, connect to the original schema with a migration account that can run DDL.

| Saver | Action during preparation |
| --- | --- |
| PostgreSQL | Run `PostgresSaver.builder().datasource(migrationDataSource).createOption(CreateOption.CREATE_IF_NOT_EXISTS).build()` on the existing schema. See the [PostgreSQL example](#postgresql-example). |
| MySQL and Oracle | Build the saver with `managedCheckpoints(true)` and `createOption(CreateOption.CREATE_IF_NOT_EXISTS)`. See [MySQL](mysql-checkpoint.md) or [Oracle](oracle-checkpoint.md) for required permissions. |
| MongoDB replica set, Redis single primary, or local files | Back up the original store and allow room for a copy of old history. Leave the cutover method for step 3. See [MongoDB](mongodb-checkpoint.md), [Redis](redis-checkpoint.md), or [local files](local-checkpoint.md). |

After preparing a relational database, start the application saver with `CreateOption.CREATE_NONE`. `CREATE_OR_REPLACE` drops existing tables.

## 2. Roll out and test mixed versions {#rollout}

**When**　After testing the backup and completing store preparation.

1. Set the Spring AI Alibaba BOM or direct Graph Core dependency to `2.1.0.1`. Run the command below in your application module and check that the output contains `spring-ai-alibaba-graph-core:jar:2.1.0.1`. Package the app and upgrade one deployment at a time. Keep the saver, storage location, serializer, and graph configuration. Leave the per-key options off.

   ```bash
   mvn dependency:tree -Dincludes=com.alibaba.cloud.ai:spring-ai-alibaba-graph-core
   ```

2. Before stopping the last old instance, choose a test thread. Write progress to the original `threadId` on the upgraded app. Read it using the old app and confirm it sees the new value. To check across instances, use a newly built saver for the read or configure `maxCachedThreads(0)` on an old JDBC or file saver that supports the option.
3. Upgrade the remaining readers and writers. Assign each `threadId` to one executor at a time during the rollout. If the mixed-version check fails, keep the current write format while investigating.

## 3. Pause writes and cut over {#cutover}

**Proceed when all three checks pass**

- Every app using the store is running `2.1.0.1`, and the instance list contains no old processes.
- Incoming work and scheduled jobs are paused. In-flight runs, checkpoint writes, archive jobs, and pruning have finished. Old instances and credentials can no longer write.
- A recoverable pre-cutover backup was taken with writes paused. Record the restore point.

Use **one migration job** to connect to the original store and run the Java call for your saver.

| Saver | Cutover call | After the call succeeds |
| --- | --- | --- |
| PostgreSQL | `postgresSaver.activateCheckpointV1Writes();` | Keep traffic paused and go to step 4. |
| MySQL, Oracle, MongoDB, Redis, or local files | `saver.activateManagedCheckpointWrites();` | Restart the upgraded app or rebuild the saver and recompile the graph, then go to step 4. |

If the call fails, keep writes paused. Use the saver guide to check permissions, storage space, and history mappings before proceeding.

## 4. Verify and restore traffic {#verify}

**When**　After the cutover call returns successfully and any required restarts are complete.

1. Use the upgraded app and the original `threadId` to resume a workflow that was paused before cutover. Confirm it completes its next step and saves new progress.
2. Read the thread with a newly built saver. Confirm both its old history and the latest progress are available. If the application branches from history in production, test a fork as well.
3. Restore traffic after the checks pass. To reduce the cost of saving large state, try [offloading, deltas, or untracked keys](persistence.md#large-state) on a few workflows. Keep garbage collection in its default observation mode until you have reviewed archive retention.

If you enable offloading, test cold recovery with a 10 MiB payload. Restart and resume at a node that does not use the key. Body reads and bytes should both be zero. Then read the key and confirm it has the original value. [Recovery metrics](postgresql-checkpoint-migration.md#collection-metrics)

## Example: Migrate a PostgreSQL approval workflow {#postgresql-example}

In a staging database, use your application's `PostgresSaver` to pause a workflow before the `review` node. Run each block in a process using the indicated version. Use the same schema and serializer throughout. In the example, `saver` is the application's PostgreSQL saver. The `migrationDataSource` connects to that schema as the migration account.

**1. Save a pending approval in `2.1.0.0`.** Use a thread ID you have not used before. The application saver can use `CreateOption.CREATE_NONE` once the old application has created the schema.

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

Create the test workflow on the old instance.

```java
graph.stream(Map.of("status", "PENDING"), thread).blockLast();
```

**2. Prepare the schema and check mixed-version writes.** Run the first block in a `2.1.0.1` migration process. In the upgraded app, build the same `graph` and `thread` and run the second block. In the still-running `2.1.0.0` app, read with a new saver and run the third block. It should print `READY`.

```java
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;

PostgresSaver.builder()
        .datasource(migrationDataSource)
        .createOption(CreateOption.CREATE_IF_NOT_EXISTS)
        .build();
```

```java
// 2.1.0.1 saves an update while the workflow stays paused.
graph.updateState(graph.getState(thread).config(), Map.of("status", "READY"));
```

```java
// 2.1.0.0 reads the same thread ID. Expect READY.
System.out.println(graph.getState(thread).state().value("status").orElseThrow());
```

**3. Cut over after draining writes.** After the [step 3 checks](#cutover) pass, run this code with `2.1.0.1` on the same schema. The schema objects were prepared in the previous step.

```java
var migrationSaver = PostgresSaver.builder()
        .datasource(migrationDataSource)
        .createOption(CreateOption.CREATE_NONE)
        .build();
migrationSaver.activateCheckpointV1Writes();
```

To check the state with a PostgreSQL client, run this read-only query on the same schema. Expect `true` during step 2 and `false` after cutover. In `psql`, these appear as `t` and `f`.

```sql
SELECT legacy FROM graph_checkpoint_write_format WHERE singleton;
```

**4. Resume the approval on the upgraded app.** Run this code in the `2.1.0.1` app. It should print `APPROVED`. Restore traffic after the checks in step 4 pass.

```java
var result = graph.invoke(Map.of(), thread.withResume()).orElseThrow();
System.out.println(result.value("status").orElseThrow());
```

## Roll back {#rollback}

| Current stage | Action |
| --- | --- |
| Before calling the cutover method | Roll the application back to `2.1.0.0` against the existing store. It can read progress written during the compatibility period. |
| After cutover | Roll back to an application build that supports managed reads and writes. If you need `2.1.0.0`, keep writes paused, restore the pre-cutover backup recorded in step 3, and confirm the recovery point before reconnecting traffic. Progress written after that backup is outside the recovery point. |

## How cutover works and what it covers {#background}

Upgrading the dependency and switching the store are separate actions. During the compatibility period, `2.1.0.1` writes the old format (bare state) that `2.1.0.0` can read. After explicit cutover, new writes use the managed format `checkpoint-v1`. If you only need the application upgrade, you can stay in compatibility mode. Schedule cutover before enabling the per-key options.

The upgraded application can read identifiable old records directly. Older MongoDB or Redis archives without thread mappings, legacy file archives, and custom payload stores require separate handling. Follow the guide for your saver.
