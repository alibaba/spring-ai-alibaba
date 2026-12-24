# RocketMQ Transport

`@agentrt/rocketmq` 是 Runtime 和受管 Pi Worker 共用的 [Node.js 消息传输包](src/index.ts)。实际派发在 [Runtime Server](../server/src/dispatch.ts) 中运行。Pi 进程自行订阅，平台 Hands 使用 Java SDK。

![派发、定向控制与执行授权](../../docs/assets/dispatch-zh.svg)

- `turn-ready` 由有空闲槽位的同构 Pi 副本竞争接收。持有通知的实例向 Runtime 携带 `dispatchId` 认领工作。
- `turn-owner` 使用实例 ID 定向发送控制。实例仍需校验当前任务与租约。
- `hands-commands`、`hands-controls` 和 `hands-updates` 使用执行 ID 关联命令、控制及回执。不同 Topic 之间允许乱序。

运行期消息、平台资源变更与客户端的会话事件有不同的消费者。订阅客户端只连接 HTTP 或 SSE。查看[部署配置与 Topic 表](../../cloud-agents/docs/cloud-rocketmq.md)、[三种派发方式](../../docs/zh/runtime/dispatch.md)和[多实例订阅](../../docs/zh/runtime/subscriptions.md)。
