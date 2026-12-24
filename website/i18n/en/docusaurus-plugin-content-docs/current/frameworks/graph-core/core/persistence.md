---
title: "Checkpoints and recovery"
description: "Continue conversations, resume approvals, and reduce the cost of saving large state."
---

# Checkpoints and recovery

A checkpoint saves the state of a run and where it should continue. Reuse a stable `threadId` for the same conversation or workflow so your application can find its progress.

| When you need it | What to do |
| --- | --- |
| A support assistant needs to pick up an earlier conversation | Use the conversation ID as the `threadId`. Send the next message on that thread and the graph will reuse its state. |
| An approval, manual review, or long workflow needs to wait | Save its progress with a persistent saver. When the response arrives, resume from the pause on the same thread. |
| Documents or search results make every save slow | Offload the keys that take up space. If an approval step only needs the request ID and decision, resuming it leaves the extracted PDF text unread. |

If checkpoints have become slow to save or restore, see [how to reduce checkpoint size](#large-state). If you already have `2.1.0.0` checkpoints, follow the [upgrade and migration guide](checkpoint-rolling-upgrade.md) before enabling these options.

## Configure checkpoints

1. Choose a saver. For a quick test in one process, use `MemorySaver`. To recover after an application restart, choose [a file or database saver](#choose-a-saver) and keep its storage available.
2. Register the saver when compiling the graph. The approval workflow below pauses before `review`.
3. Pass a stable business ID such as a request or conversation ID to `RunnableConfig.threadId(...)`.

```java
var saver = SaverConfig.builder().register(MemorySaver.builder().build()).build();
var graph = new StateGraph(() -> Map.of("events", new AppendStrategy()))
        .addNode("review", node_async(state ->
                Map.of("events", List.of(state.value("decision", String.class).orElseThrow()))))
        .addEdge(START, "review")
        .addEdge("review", END)
        .compile(CompileConfig.builder().saverConfig(saver).interruptBefore("review").build());
```

[Complete approval example](https://github.com/alibaba/spring-ai-alibaba/blob/main/examples/documentation/src/main/java/com/alibaba/cloud/ai/examples/documentation/graph/core/PersistenceExample.java)

## Inspect and resume

```java
var thread = RunnableConfig.builder().threadId("approval-1").build();

graph.stream(Map.of("events", List.of("submitted")), thread).blockLast();
var paused = graph.getState(thread);

var approved = graph.updateState(paused.config(), Map.of("decision", "approved"));
var result = graph.invoke(Map.of(), approved.withResume()).orElseThrow();
```

- **Start a new turn** with `invoke(inputs, thread)`. The graph starts at the beginning using the thread's existing state.
- **Resume a paused run** with `invoke(inputs, thread.withResume())`. If approval first changes the state, resume using the configuration returned by `updateState(...)`. Pass any temporary values you need in `inputs`.
- **Inspect or try historical state** by selecting a snapshot with `getStateHistory(thread)`. Use `forkState(...)` to start a separate branch and keep the current progress. See [Time travel](/docs/frameworks/graph-core/examples/time-travel).

## Reduce checkpoint size {#large-state}

For basic recovery, register a saver. If checkpoints become slow to write or load, configure individual top-level state keys. These options are available in Graph Core `2.1.0.1`. They are off by default. Nodes keep using the usual state API.

| Problem | Configuration |
| --- | --- |
| A document or search result is large, and many steps skip it | Pair the saver with its body store (BlobStore) and set `externalizeCheckpointKeys("documents")`. Resuming loads the body when code accesses that value. |
| Message history grows through small updates | Add the message key to the offload list and enable `checkpointDeltaKeys("messages")`. Use `MessageIdStrategy` for updates and deletions by message ID. |
| A connection handle or request context is needed only during the current run | Keep it in memory with `untrackedCheckpointKeys("requestContext")`. Resupply it as resume input or rebuild it in the run. |

For the approval example, use the [saver guide](#choose-a-saver) to create `saver` and `blobs`, then offload `documents`. The request ID and decision continue to be saved as ordinary state.

```java
var config = CompileConfig.builder()
        .saverConfig(SaverConfig.builder().register(saver).build())
        .checkpointBlobStore(blobs)
        .externalizeCheckpointKeys("documents")
        .interruptBefore("review")
        .build();
```

Serializing the whole state, iterating all values, or applying an update that requires the previous value can still load the body. When you turn off delta writes for a key, keep the original BlobStore, namespace, and historical reducer so existing runs can recover. Use the same storage location, serializer, and blob namespace across instances that resume the same workflows. Keep untracked keys out of the offload list and out of durable `Send` inputs.

### Update and delete messages by ID

Use `MessageIdStrategy` for the message key. Sending a message with the same ID updates it in place, and sending a `RemoveMessage` deletes it. The two update maps below are separate node results.

```java
var message = UserMessage.builder().text("Updated text")
        .metadata(Map.of(MessageIdStrategy.MESSAGE_ID, "message-42"))
        .build();
var replaceUpdate = Map.of("messages", message);
var deleteUpdate = Map.of("messages", new RemoveMessage("message-42"));
```

To save message deltas, both offload `messages` and set `checkpointDeltaKeys("messages")`. After turning off delta writes for a custom strategy, use `registerCheckpointDeltaReader(...)` to keep reading history written with that strategy.

## Choose a saver {#choose-a-saver}

| Need | Guide |
| --- | --- |
| A multi-instance app with an existing relational database | [PostgreSQL](postgresql-checkpoint.md), [MySQL](mysql-checkpoint.md), [Oracle](oracle-checkpoint.md) |
| An existing MongoDB replica set or Redis single primary | [MongoDB](mongodb-checkpoint.md), [Redis](redis-checkpoint.md) |
| A single host that must resume after a process restart | [FileSystemSaver](local-checkpoint.md) |
| Local development or testing within one process | [MemorySaver](local-checkpoint.md) |

## Keep history and reclaim payload storage {#retention}

Set the amount of active history to keep with `checkpointsNumRetained(n)`. Archive a finished thread with `saver.release(config)`. Once you have set an archive retention period, use `saver.pruneArchivedThreads(retention, batchSize)` to prune on that schedule. Payloads still referenced by history or archives are retained.

Blob garbage collection defaults to observation only. Review candidates with `blobs.collectGarbage(grace, batchSize)`, or schedule it with `scheduleGarbageCollection(interval, grace, batchSize)`. After verifying your retention policy, call `blobs.setDeletionEnabled(true)` to allow deletion for the namespace. Set it to `false` to return to observation. [See monitoring metrics](postgresql-checkpoint-migration.md#collection-metrics)
