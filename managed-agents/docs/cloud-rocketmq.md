# RocketMQ LiteTopic 部署

Agent Service 内嵌 Durable 的 Turn 调度器，Agent Service 与 Hands 使用 Durable 的工具投递。PostgreSQL 保存调度和执行事实，MQ 负责传递，SSE 从 Durable 账本重放。

| Topic | Consumer group | Use |
| --- | --- | --- |
| managed-turn-ready | managed-turn-ready-runner | Durable Turn dispatch through a NORMAL Topic |
| managed-turn-signal | managed-turn-signal | Thread work and control hints |
| managed-turn-owner | managed-turn-owner | Turn owner signals |
| managed-hands-commands | managed-hands-worker | Tool execution and query |
| managed-hands-controls | managed-hands-worker-controls | Tool cancellation |
| managed-hands-updates | managed-hands-brain | Execution progress and results |

`managed` 是默认拓扑前缀。为每个独立执行部署设置 `MANAGED_DURABLE_MQ_NAMESPACE`，或者设置 Helm 的 `durable.mqNamespace`。同一部署的 Agent Service 和 Hands 使用相同的前缀和代理地址。

自建 RocketMQ 需要支持 LiteTopic 的 Broker 和 Cluster Proxy。设置 `ROCKETMQ_HOME`、`MANAGED_MQ_NAMESRV` 和 `MANAGED_MQ_CLUSTER` 后运行 [managed-mq-init.sh](../deploy/managed-mq-init.sh)。Proxy 启用 `enableProxyAutoRenew`。Proxy 的最小轮询时长和预留时长应适配当前 Scheduler 的 1 秒接收等待，本地 Proxy 可分别设置为 100 毫秒。Owner 消费组使用显式订阅，其属性中省略 `lite.sub.wildcard`。RocketMQ 5.5.1 根据键是否存在开启通配订阅。

阿里云托管 RocketMQ 需使用支持 LiteTopic 集群消费的实例。[云资源脚本](../deploy/managed-cloud-mq-init.py) 创建一个 NORMAL Turn 派发 Topic 和五个 LITE 父 Topic。Turn 派发使用 SimpleConsumer 有界批量接收。LiteTopic 的共享组使用 `CLUSTERING`，owner 组使用 `LITE_SELECTIVE`。

[阿里云 LiteTopic](https://www.alibabacloud.com/help/en/apsaramq-for-rocketmq/cloud-message-queue-rocketmq-5-x-series/developer-reference/litetopic)
