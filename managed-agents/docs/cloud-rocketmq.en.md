# RocketMQ LiteTopic deployment

Agent Service runs the Durable Turn scheduler. Agent Service and Hands use Durable tool delivery. PostgreSQL persists scheduling and execution facts, RocketMQ delivers messages, and SSE replays the Durable event log.

| Topic | Consumer group | Use |
| --- | --- | --- |
| managed-turn-ready | managed-turn-ready-runner | Durable Turn dispatch through a NORMAL Topic |
| managed-turn-signal | managed-turn-signal | Thread work and control hints |
| managed-turn-owner | managed-turn-owner | Turn owner signals |
| managed-hands-commands | managed-hands-worker | Tool execution and query |
| managed-hands-controls | managed-hands-worker-controls | Tool cancellation |
| managed-hands-updates | managed-hands-brain | Execution progress and results |

`managed` is the default topology prefix. Set `MANAGED_DURABLE_MQ_NAMESPACE`, or `durable.mqNamespace` in Helm, for each independent deployment. Agent Service and Hands share the prefix and proxy endpoint.

Self-managed RocketMQ requires a LiteTopic-capable Broker and Cluster Proxy. Set `ROCKETMQ_HOME`, `MANAGED_MQ_NAMESRV` and `MANAGED_MQ_CLUSTER`, then run [managed-mq-init.sh](../deploy/managed-mq-init.sh). Enable `enableProxyAutoRenew` on the Proxy. The proxy minimum long-poll timeout and reserve must fit the scheduler's configured receive wait. For a dedicated local proxy, use 100 milliseconds for each. Omit `lite.sub.wildcard` on the explicit owner subscription group. RocketMQ 5.5.1 enables wildcard subscription when the attribute key is present.

For Alibaba Cloud RocketMQ, use an instance that supports LiteTopic clustering consumption. The [cloud provisioning script](../deploy/managed-cloud-mq-init.py) provisions the NORMAL Turn dispatch Topic and five LITE parent Topics. Turn dispatch uses SimpleConsumer. The LiteTopic groups use `CLUSTERING` for shared delivery and `LITE_SELECTIVE` for owner signals. Verify shared and owner delivery on the instance before deploying.

[Alibaba Cloud LiteTopic](https://www.alibabacloud.com/help/en/apsaramq-for-rocketmq/cloud-message-queue-rocketmq-5-x-series/developer-reference/litetopic)
