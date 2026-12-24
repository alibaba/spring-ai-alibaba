---
title: "本地文件与内存检查点"
description: "在单机重启后从文件恢复，或用内存 Saver 试跑恢复流程。"
---

# 本地文件与内存检查点

单机应用重启后还需要恢复进度时，使用 `FileSystemSaver`。本地开发或单进程测试使用 `MemorySaver`，并在测试恢复时复用原 Saver 实例。内存检查点随进程退出而消失。

## 配置

新目录和新建的内存 Saver 默认使用新版检查点。本机目录需支持文件锁、原子替换和目录同步。多个本机进程应使用同一真实目录，备份时保留整个目录。跨主机部署请用[数据库 Saver](persistence.md#choose-a-saver)。

```java
var saver = FileSystemSaver.builder()
        .targetFolder(Path.of("/var/lib/my-app/graph"))
        .build();
var blobs = saver.checkpointBlobStore("my-graph");
```

把 `saver` 注册到图。要在测试中换用内存，将 Saver 改为 `MemorySaver.builder().build()`。如需外置大键，按[大状态配置](persistence.md#large-state)绑定 `blobs`。

## 升级已有文件

1. 备份整个目录，预留一份旧历史副本的空间，并按[滚动升级指南](checkpoint-rolling-upgrade.md)更新应用。
2. 停止向该目录写入的执行和归档任务。调用 `activateManagedCheckpointWrites()`，再重启应用，或重建 Saver 后重新编译图。
3. 使用原 `threadId` 验证恢复。已有活动记录可以直接恢复。需要恢复某个旧的 `-vN.saver` 归档时，先确认对应线程，将选中的文件复制到隔离目录并命名为 `thread-<id>.saver`，再从该目录恢复。

正文回收默认只观测。新归档用 `pruneArchivedThreads(retention, batchSize)` 按保留期裁剪。参见[保留、回收和监控](persistence.md#retention)。
