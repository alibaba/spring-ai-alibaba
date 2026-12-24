---
title: "MySQL checkpoints"
description: "Save and resume workflows in MySQL, or upgrade existing checkpoints."
---

# MySQL checkpoints

If your application already uses MySQL, use it to save the progress of conversations, approvals, and other workflows. Use MySQL 8.0 with InnoDB tables.

## New deployments

1. Initialize the new schema with the migration account and `CREATE_IF_NOT_EXISTS`. New checkpoint tables use the new format by default.
2. Start the application with `CREATE_NONE`. To offload payloads or save deltas, build the saver and blob store with the same `DataSource`. Use the same `DataSource` for parent and child graphs you need to fork together.

```java
import com.alibaba.cloud.ai.graph.checkpoint.savers.mysql.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.mysql.MysqlCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.mysql.MysqlSaver;

var saver = MysqlSaver.builder()
        .dataSource(dataSource)
        .createOption(CreateOption.CREATE_NONE)
        .build();
var blobs = new MysqlCheckpointBlobStore(dataSource, "support-workflow");
```

Register `saver` with your graph. If you created `blobs`, follow the [large state guide](persistence.md#large-state) to select the keys to optimize. For large documents, size `max_allowed_packet` on both MySQL and Connector/J for the largest payload plus encoding overhead.

## Upgrade existing checkpoints

1. Back up the database and schedule a schema update window. Use the migration account to initialize the existing schema with `managedCheckpoints(true)` and `CREATE_IF_NOT_EXISTS`. The migration account needs permission to create and alter tables and create triggers. Check whether the target server’s binary logging settings allow that account to create triggers.
2. Follow the [rolling upgrade guide](checkpoint-rolling-upgrade.md) to upgrade all readers and writers. With the old application, check the progress saved by the new application during the compatibility period.
3. Drain and isolate old writers, then call `activateManagedCheckpointWrites()` in the same schema. Restart the application or rebuild the saver and recompile the graph. Resume with the original `threadId` and serializer. Existing checkpoints can stay as they are.

## Keep workflow history

Set your policy for active history and archives first. Blob garbage collection defaults to observation only. See [retention, collection, and monitoring](persistence.md#retention).
