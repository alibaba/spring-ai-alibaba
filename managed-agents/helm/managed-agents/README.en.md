# Managed Agents Helm chart

Four services and two schema jobs. The `-public` Service selects only Gateway, which uses port `8080` for the console and management APIs and port `8084` for sessions. Gateway needs no application Secret. Configure separate Secrets for the other three services.

`durable.mqReceiveWaitMs` controls Agent Service's RocketMQ Turn dispatch receive
wait in milliseconds. It defaults to 10000. Set it to meet the long-poll minimum
of the RocketMQ Proxy used by your deployment.

```sh
helm template managed managed-agents/helm/managed-agents \
 --set imageRepository=registry.example.com/managed \
 --set schema.existingSecret=managed-migration \
 --set control-plane.existingSecret=managed-control \
 --set agent-service.existingSecret=managed-service \
 --set tool-worker.existingSecret=managed-hands
```

[Deployment](../../deploy/README.en.md)
