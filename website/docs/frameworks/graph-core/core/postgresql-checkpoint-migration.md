---
title: "PostgreSQL 检查点迁移与运维"
description: "升级已有 PostgreSQL 检查点，设置历史保留，并验证正文回收和恢复。"
---

# PostgreSQL 检查点迁移与运维

新部署可以直接初始化 schema 并使用新版检查点。已有 `2.1.0.0` 数据时，先完成[滚动升级](checkpoint-rolling-upgrade.md)，等旧应用退出后再切换。保留原 schema、序列化器和业务线程 ID。

## 初始化和切换 {#initialize-and-switch}

1. 用有建表权限的迁移账号连接目标 schema，按下面的方式初始化。存量库先备份，在副本演练并预留历史回填的锁定窗口。已有表使用 `CREATE_IF_NOT_EXISTS`。选用 `CREATE_OR_REPLACE` 会删除原有检查点表。
2. 初始化已有发布版 schema 后，新实例在兼容期继续写旧格式。应用用 `CREATE_NONE` 启动。用旧应用验证新版刚保存的进度，完成全部读写实例的升级。
3. 排空兼容期写入和归档任务，并隔离旧写入方。用迁移账号调用 `migrationSaver.activateCheckpointV1Writes()`，再恢复业务流量。这个切换会拒绝后续的旧格式写入，原检查点仍可直接恢复。

```java
var migrationSaver = PostgresSaver.builder()
        .datasource(migrationDataSource)
        .createOption(CreateOption.CREATE_IF_NOT_EXISTS)
        .build();
```

切换后先试恢复一条旧会话和一个暂停的审批，再逐键开启[大状态选项](persistence.md#large-state)。若同一线程被两个新版实例同时恢复，其中一个会被拒绝。等进行中的执行结束后，用同一 `threadId` 重试。

## 保留历史与清理正文 {#retention}

按[检查点保留指南](persistence.md#retention)设置活动历史和归档的保留策略。打开正文删除前，先检查候选量和恢复指标。归档裁剪会保留仍被父流程引用的子检查点。正文删除前会重新确认正文是否仍被引用或正在读取。

## 回收与恢复指标 {#collection-metrics}

将应用的 `MeterRegistry` 传给正文存储。

| 指标 | 怎么用 |
| --- | --- |
| `spring.ai.alibaba.checkpoint.resume.blob.reads`、`spring.ai.alibaba.checkpoint.resume.blob.bytes` | 验证冷恢复。恢复执行只用到小字段时，两项应为零。 |
| `spring.ai.alibaba.checkpoint.blob.gc.candidates`、`spring.ai.alibaba.checkpoint.blob.gc.candidate.bytes` | 在观测期检查候选数量和大小，估算可回收空间。 |
| `spring.ai.alibaba.checkpoint.blob.gc.deleted`、`spring.ai.alibaba.checkpoint.blob.gc.deleted.bytes` | 观测期应无实际删除。启用删除后用来核对回收量。 |
