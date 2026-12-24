# Cloud Agents 的 RocketMQ 派发

待执行的 Turn 由空闲 Pi Worker 竞争领取。需要找到特定实例或工具执行时使用 LiteTopic。Runtime 内置派发模块，和 Pi Worker 一样通过 RocketMQ Node.js SDK 直连 Broker。Hands Worker 使用 Java SDK。外部 Worker 可以只用 HTTP 长轮询，本地 App Server 的内嵌 Worker 通过进程内通知调度。三种方式共用 `agentrt.v1`。

![任务派发与工具回执](../../docs/assets/dispatch-zh.svg)

| Topic 后缀 | 消费组后缀 | 消息去向 |
| --- | --- | --- |
| `turn-ready` | `turn-ready-runner` | Pi 每有一个空闲槽位就从普通 Topic 接收一条通知，由 Runtime 核对派发标识后授予租约。 |
| `turn-owner` | `turn-owner` | 当前 Pi 实例只订阅自己的实例 ID。收到信号后重新核对租约和待处理的控制指令。 |
| `hands-commands` | `hands-worker` | Hands 按执行 ID 认领、查证已有记录，启动工具前再次核验授权。 |
| `hands-controls` | `hands-worker-controls` | 用独立订阅接收取消请求，沿用原执行 ID。 |
| `hands-updates` | `hands-brain` | Runtime 按执行 ID、尝试编号和回执 ID 校验并保存进展或结果。 |
| `platform-changes` 和 `session-changes` | `platform-projection` 和 `session-index` | 独立传递权限、配置和会话索引变更。 |

初始化脚本同时为其他调度器预留 `turn-signal`。独立 Runtime 使用 `turn-owner` 定向通知实例。三个 Hands 消费组共享订阅各自的全部子主题，每个子主题对应一个执行 ID。不同 Topic 的控制和结果可能乱序，Runtime 在会话锁内核验尝试编号。

Pi 启动时生成实例 ID，完成初始全量订阅同步，再注册自己的 `turn-owner` 子主题，最后开始领取 Turn。重启时使用新的实例 ID。旧实例收到延迟的控制信号时，仍须核对会话、Turn、运行 ID 和租约代次。请通过仓库的 pnpm 工作区构建镜像，保留 [Node SDK 1.1.2 订阅顺序补丁](../../patches/rocketmq-client-nodejs@1.1.2.patch)，避免初始化时的空订阅覆盖实例订阅。

## 投递与恢复

Runtime 在保存任务的事务里写入派发记录。执行副本领取到期记录，在事务外发布消息，Broker 确认后按领取凭证更新派发记录。若迟迟无人认领，Runtime 会安排重发。认领成功后，下一次检查改为租约到期时间。过期消息无法领取其他 Turn。工具启动后即使 Worker 退出，新实例仍按原执行 ID 查证。无法确认外部执行结果时进入核验流程。

命令只携带标识和路由信息。Hands 用 AES-GCM 加密回执，超过 1 MiB 的回执直接调用带鉴权的执行接口。模型输入和工具参数在授权后读取。MQ 中断时待发记录保留在数据库，受管 Worker 不会切换为无目标的 HTTP 认领。

## 长工具与派发控制

Hands 启动异步工具后，先用 `executionId` 作为句柄报告运行中，释放本次认领。完成事件保存在 Hands 执行存储的待发记录中，发布成功后确认。共享存储的替换实例也能续发。Runtime 收到完成回执即可推进原 Turn。若 30 秒仍未收到回执，Runtime 按原执行号查证。即使完成先于运行中回执到达，也只采用已授权的同一执行结果。结果不明时保留核验状态。

每个 Runtime 副本用 `AGENTRT_DISPATCH_CONCURRENCY` 限制在途发布，默认 16，范围 1 到 128。控制消息优先，批量领取为普通任务保留槽位。Broker 接收后仍无人认领时退避重发。`turn-owner` 要等 Pi 校验运行 ID 和租约代次并上报 `worker/confirmSignal`，或等该租约失效。`turn.control_received` 只表示实例收到指令，暂停、取消和追加指令的最终效果以会话事件为准。

Pi 和 Hands 每 5 秒登记实例，连续 15 秒未续报便停止新认领。实例容量按有效租约计算。排空或心跳超时不撤销已有租约。Pi 必须满足任务的 Harness 和状态版本约束。请参阅[运行观测与单实例排空](../../docs/zh/cloud/operations.md)。

## 配置

同一套部署使用相同的代理地址和命名空间。默认前缀是 `managed`，不同部署应使用不同前缀。参见[部署设置](../deploy/README.md#云端任务派发)。

自建 RocketMQ 需要支持 LiteTopic 的 Broker 和 Cluster Proxy。设置 `ROCKETMQ_HOME`、`MANAGED_MQ_NAMESRV` 和 `MANAGED_MQ_CLUSTER` 后运行 [managed-mq-init.sh](../deploy/managed-mq-init.sh)。Proxy 启用 `enableProxyAutoRenew`。Proxy 的最小轮询时长和预留时长应适配当前 Scheduler 的 1 秒接收等待，本地 Proxy 可分别设置为 100 毫秒。Owner 消费组使用显式订阅，其属性中省略 `lite.sub.wildcard`。RocketMQ 5.5.1 根据键是否存在开启通配订阅。

阿里云托管 RocketMQ 需使用支持 LiteTopic 集群消费的实例。[云资源脚本](../deploy/managed-cloud-mq-init.py) 创建一个 NORMAL Turn 派发 Topic 和五个 LITE 父 Topic。Turn 派发使用 SimpleConsumer 有界批量接收。LiteTopic 的共享组使用 `CLUSTERING`，owner 组使用 `LITE_SELECTIVE`。

[阿里云 LiteTopic](https://www.alibabacloud.com/help/en/apsaramq-for-rocketmq/cloud-message-queue-rocketmq-5-x-series/developer-reference/litetopic)
