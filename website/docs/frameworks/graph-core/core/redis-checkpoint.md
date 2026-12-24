---
title: "Redis 单主检查点"
description: "用 Redis 单主保存流程进度并迁移旧检查点。"
---

# Redis 单主检查点

已有 Redis 单主的应用可以在其中保存工作流进度。托管检查点已在 Redis 7.4 单主验证。Redis Cluster 的托管模式留待后续。

## 新部署

- 使用 Redisson 的 `useSingleServer()`。让 Saver、正文存储，以及需要一起分叉的父子图共用一个 `RedissonClient`。各应用实例连接同一逻辑数据库，使用一致的序列化器和正文命名空间。
- Redis 使用 `maxmemory-policy noeviction`，允许运行 `INFO`，Saver 保留默认 TTL `-1`。如果 Redis 重启也要保留进度，启用 AOF，并按可接受的数据丢失范围配置同步策略。

```java
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;

var saver = RedisSaver.builder().redisson(redissonClient).build();
var blobs = new RedisCheckpointBlobStore(redissonClient, "support-workflow");
```

新存储默认使用新版检查点。把 `saver` 注册到图，需要外置正文时按[大状态配置](persistence.md#large-state)绑定 `blobs`。

## 升级已有检查点

1. 备份 Redis 并预留一份旧历史副本的空间。保持原逻辑数据库、键映射和序列化器。托管模式要求 TTL 为 `-1`。
2. 按[滚动升级指南](checkpoint-rolling-upgrade.md)更新所有实例。排空旧执行、写入和归档后，调用 `activateManagedCheckpointWrites()`，再重启应用，或重建 Saver 后重新编译图。
3. 用原 `threadId` 验证恢复，确认旧记录的 ID 和顺序得到保留。失去线程对应关系的旧归档和自定义正文需要单独迁移。上线前用最长的线程历史演练。历史迁移、分叉或裁剪单次操作涉及超过 3,000 个 Redis 键时会被整体拒绝。

正文回收默认只观测。参见[保留、回收和监控](persistence.md#retention)。
