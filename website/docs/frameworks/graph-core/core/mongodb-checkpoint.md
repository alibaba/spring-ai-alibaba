---
title: "MongoDB 副本集检查点"
description: "用现有 MongoDB 副本集恢复业务流程，并迁移旧检查点。"
---

# MongoDB 副本集检查点

应用已有 MongoDB 副本集时，可以用同一个数据库保存会话和工作流进度。托管检查点已在 MongoDB 7.0 副本集验证。

## 新部署

用包含副本集名称和多个成员地址的连接串。让 Saver、正文存储，以及需要一起分叉的父子图共用一个 `MongoClient` 实例和数据库。多实例应用使用相同的序列化器和正文命名空间。新数据库默认使用新版检查点。

```java
import com.alibaba.cloud.ai.graph.checkpoint.savers.mongo.MongoCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.mongo.MongoSaver;

var saver = MongoSaver.builder()
        .client(mongoClient)
        .databaseName("check_point_db")
        .build();
var blobs = new MongoCheckpointBlobStore(mongoClient, "check_point_db", "support-workflow");
```

把 `saver` 注册到图。要保存可能超过单文档大小限制的提取文本或其他大字段，按[大状态配置](persistence.md#large-state)绑定 `blobs` 并外置该键。

## 升级已有检查点

1. 备份检查点数据库，并预留一份旧历史副本的空间。保持原数据库和序列化器，确认迁移账号可创建集合和索引。
2. 按[滚动升级指南](checkpoint-rolling-upgrade.md)更新所有实例。排空旧执行、写入和归档后，调用 `activateManagedCheckpointWrites()`。重启应用，或重建 Saver 后重新编译图。
3. 用原 `threadId` 验证恢复和历史。新版会接续可识别的旧记录，保留原 ID 和顺序。已经失去线程对应关系的旧归档和自定义正文存储需要单独迁移。

正文回收默认只观测。参见[保留、回收和监控](persistence.md#retention)。
