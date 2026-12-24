# Managed Agents Helm chart

四个服务和两个 schema Job。`-public` Service 只指向 Gateway。Gateway 通过 `8080` 访问控制台和管理 API，通过 `8084` 访问 Agent Service 的会话 API。Gateway 无需业务 Secret，其他三个服务分别配置独立 Secret。

默认连接独立 Runtime 和外部受管 Pi 1.10.0 Worker。若用 Chart 部署 Worker，设置 `piWorker.enabled=true`、`piWorker.image` 和 `piWorker.existingSecret`，默认两个同构副本。按 `deploy/pi-worker.env.example` 单独配置模型密钥和仅可认领 Pi 的令牌。Agent Service 只保存模型连接元数据。

设置 `managedAdmission=drain` 可暂停新会话和新 Turn，保留原审批、回执与恢复。默认值为 `active`。等全部 Agent Service 副本更新后，按[暂停准入与回滚](../../deploy/README.md#暂停准入与回滚)核对存量。

`durable.mqReceiveWaitMs` 配置 Agent Service 接收 RocketMQ Turn dispatch 的等待时间，
单位为毫秒，默认 10000。请按部署所用 RocketMQ Proxy 的长轮询下限配置。

```sh
helm template managed cloud-agents/helm/managed-agents \
 --set imageRepository=registry.example.com/managed \
 --set schema.existingSecret=managed-migration \
 --set control-plane.existingSecret=managed-control \
 --set agent-service.existingSecret=managed-service \
 --set tool-worker.existingSecret=managed-hands
```

[Deployment](../../deploy/README.md)
