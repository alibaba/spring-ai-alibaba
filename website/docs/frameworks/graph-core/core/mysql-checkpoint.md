---
title: "MySQL 检查点"
description: "在 MySQL 保存并恢复工作流，或升级现有检查点。"
---

# MySQL 检查点

业务已使用 MySQL 时，可将会话、审批等流程的进度保存在现有数据库。请使用 MySQL 8.0 和 InnoDB 表。

## 新部署

1. 用迁移账号和 `CREATE_IF_NOT_EXISTS` 初始化新 schema。新建的检查点表默认写新版格式。
2. 应用用 `CREATE_NONE` 启动。需要外置正文或按键保存增量时，用同一个 `DataSource` 创建 Saver 和正文存储。需要一起分叉的父子图也使用同一个 `DataSource`。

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

把 `saver` 注册到图。如果创建了 `blobs`，按[大状态配置](persistence.md#large-state)选择需要优化的键。要外置大文档时，确认 MySQL 和 Connector/J 的 `max_allowed_packet` 都能容纳最大的单份正文及编码开销。

## 升级已有检查点

1. 备份数据库并安排一次 schema 更新窗口。用迁移账号在原 schema 上以 `managedCheckpoints(true)` 和 `CREATE_IF_NOT_EXISTS` 初始化。迁移账号需能创建和修改表及创建触发器。先确认目标库的二进制日志配置允许该账号创建触发器。
2. 按[滚动升级指南](checkpoint-rolling-upgrade.md)更新所有读写实例，并用旧应用检查新版在兼容期保存的进度。
3. 排空并隔离旧写入后，在同一 schema 上调用 `activateManagedCheckpointWrites()`。重启应用，或重建 Saver 后重新编译图。用原 `threadId` 和序列化器恢复，旧检查点无需重写。

## 保留历史

先确定活动历史和归档的保留期。正文回收默认只观测。参见[保留、回收和监控](persistence.md#retention)。
