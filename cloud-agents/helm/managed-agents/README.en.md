# Managed Agents Helm chart

Four services and two schema jobs. The `-public` Service selects only Gateway, which uses port `8080` for the console and management APIs and port `8084` for sessions. Gateway needs no application Secret. Configure separate Secrets for the other three services.

The default installation connects to an independent Runtime and external managed Pi 1.10.0 Workers. To deploy two Pi replicas with the chart, set `piWorker.enabled=true`, `piWorker.image` and `piWorker.existingSecret`. Follow `deploy/pi-worker.env.example` to provision a dedicated Secret with model credentials and a Pi-only Worker token. Agent Service receives model metadata only.

Set `managedAdmission=drain` to pause new sessions and Turns while allowing prior approvals, callbacks and recovery. The default is `active`. Wait for all Agent Service replicas to roll out, then follow [admission control and rollback](../../deploy/README.en.md#admission-control-and-rollback).

`durable.mqReceiveWaitMs` controls Agent Service's RocketMQ Turn dispatch receive
wait in milliseconds. It defaults to 10000. Set it to meet the long-poll minimum
of the RocketMQ Proxy used by your deployment.

```sh
helm template managed cloud-agents/helm/managed-agents \
 --set imageRepository=registry.example.com/managed \
 --set schema.existingSecret=managed-migration \
 --set control-plane.existingSecret=managed-control \
 --set agent-service.existingSecret=managed-service \
 --set tool-worker.existingSecret=managed-hands
```

[Deployment](../../deploy/README.en.md)
