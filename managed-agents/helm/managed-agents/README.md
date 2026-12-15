# Managed Agents Helm chart

四个服务和两个 schema Job。`-public` Service 只指向 Gateway。Gateway 通过 `8080` 访问控制台和管理 API，通过 `8084` 访问 Agent Service 的会话 API。Gateway 无需业务 Secret，其他三个服务分别配置独立 Secret。

`durable.mqReceiveWaitMs` 配置 Agent Service 接收 RocketMQ Turn dispatch 的等待时间，
单位为毫秒，默认 10000。请按部署所用 RocketMQ Proxy 的长轮询下限配置。

```sh
helm template managed managed-agents/helm/managed-agents \
 --set imageRepository=registry.example.com/managed \
 --set schema.existingSecret=managed-migration \
 --set control-plane.existingSecret=managed-control \
 --set agent-service.existingSecret=managed-service \
 --set tool-worker.existingSecret=managed-hands
```

[Deployment](../../deploy/README.md)
