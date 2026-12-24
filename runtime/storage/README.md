# Runtime Storage

[SQLite 与 PostgreSQL 的实现](src/index.ts) 为会话、执行权、事件与工具状态提供事务。部署方式决定哪些实例能够接管工作。

| 场景 | 配置和恢复 |
| --- | --- |
| 本机 App Server | 复用 `AGENTRT_APP_HOME` 下的数据库与配置。默认路径为启动目录中的 `.agentrt/runtime.db` |
| 共享 Runtime | 各副本配置同一个 PostgreSQL `DATABASE_URL`。实例更换后重新取得租约，再继续执行 |
| 大型产物 | [objects.ts](src/objects.ts) 对接对象存储。保留数据库里的元数据及对象本体，恢复后核对产物可读性 |

[notifications.ts](src/notifications.ts) 利用 PostgreSQL 通知唤醒其他副本。已提交事件可从数据库重新读取。可选的加密实时预览只用于展示。两种消息的保留边界见[订阅恢复](../../docs/zh/runtime/subscriptions.md)。

工作区文件、外部作业和设备本地执行记录由对应环境保存。切换副本前要核对这些依赖和检查点格式。[部署指南](../../docs/zh/runtime/deployment.md) · [故障边界](../../docs/zh/runtime/recovery.md)
