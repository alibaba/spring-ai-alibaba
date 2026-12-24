# RocketMQ Relay

该 Java 进程供启用通用 outbox 通知的自建部署使用。它把 Runtime 的待发提示发布到 RocketMQ，再将收到的提示交给等待者。Worker 从 Runtime 读取任务状态并完成认领。

按部署设置 `AGENTRT_URL`、`AGENTRT_RELAY_TOKEN`、`AGENTRT_ROCKETMQ`、`AGENTRT_TOPIC` 和 `AGENTRT_CONSUMER_GROUP`。默认 Topic 为 `DurableHints`。按 Broker 的要求配置 TLS 和访问凭据。

Cloud Agents 已在 Runtime 内部实现派发，Pi 和平台 Hands 各自直连 Broker，此路径无需部署 Relay。

[Worker 选型](../README.md) · [云端消息路由](../../cloud-agents/docs/cloud-rocketmq.md) · [English](../../docs/en/runtime/dispatch.md)
