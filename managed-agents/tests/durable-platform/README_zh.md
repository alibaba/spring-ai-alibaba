# Durable 平台独立进程测试

先运行 `mvn -B -ntp -T1 clean verify`。Python 需要 `psycopg[binary]`。
使用独立测试 PostgreSQL 和 RocketMQ 5 gRPC Proxy；通过 `deploy/managed-mq-init.sh`
覆盖 topic 变量，创建 NORMAL 类型的 `durable-commands`、`durable-controls`、
`durable-events`，以及 `managed-hands`、`managed-hands-controls`、`managed-results` 消费组。

```sh
DURABLE_TEST_PG_DSN='host=localhost port=5432 dbname=postgres user=postgres password=test' \
DURABLE_TEST_MQ_ENDPOINT='localhost:8081' python3 managed-agents/tests/durable-platform/run.py
```

测试创建独立 schema，启动三个打包后的 JVM 和本地模型/资源服务。在派发后终止 Brain，
工具执行后重启 Hands，再重启 Brain；断言工具副作用仅一次、主模型调用两次、Run 成功结束，
并验证事件游标回放。测试直接读取已完成构建的 JAR，运行期间不要重新构建。日志与 schema 保留供检查，finally 会停止全部测试 JVM。
不使用真实模型或云 Sandbox 凭证。

同时验证文件、产物、预算、restore/fork、Go/Python/DSH 客户端、归档/激活与取消后的物理清理。
排队 Run 取消后立即终态，不需要启动 Brain；活动任务仍须结清后才能清理。
非法初始游标必须返回 HTTP 400/INVALID；各 SDK 另有流中游标过期后要求读取新快照的回归测试。
