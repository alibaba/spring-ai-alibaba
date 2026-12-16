# Managed Agents Kubernetes installation

Version @SERVICE_VERSION@; image repository @IMAGE_REPOSITORY@. Prepare PostgreSQL 17 with pgcrypto and RocketMQ 5 Cluster Proxy with one NORMAL Turn dispatch Topic and five LiteTopic parents. There is no Redis dependency.
Copy control.env.example, service.env.example, hands.env.example
and kubernetes-migration.env.example to private files and create a distinct Secret
for each of those roles. The public Service selects Gateway, which requires no application Secret. Agent Service hosts the Harness. Configure model credentials in the Agent Service Secret.

```sh
helm upgrade --install service ./managed-agents-@SERVICE_VERSION@.tgz \
 --namespace managed-agents --set imageRepository=@IMAGE_REPOSITORY@ \
 --set schema.only=true --set schema.existingSecret=managed-migration --wait
# Run postgres-roles.sh as the schema owner, with CONTROL_DB_PASSWORD, SERVICE_DB_PASSWORD and HANDS_DB_PASSWORD.
helm upgrade --install service ./managed-agents-@SERVICE_VERSION@.tgz \
 --namespace managed-agents --set imageRepository=@IMAGE_REPOSITORY@ \
 --set schema.existingSecret=managed-migration \
 --set control-plane.existingSecret=managed-control \
 --set agent-service.existingSecret=managed-service \
 --set tool-worker.existingSecret=managed-hands --wait
```

Control-plane workspaces/artifacts use RWX PVCs. Set durable.objects=file for a
shared Service/Hands object PVC; database, s3 and oss are also supported.
allowLocalEnvironment explicitly enables the development local Sandbox volume.
PVCs are retained on uninstall. Cloud MQ setup is documented in cloud-rocketmq.en.md.

按角色分别创建 Secret。先迁移，再授权，最后启动四个组件。Gateway 是唯一的对外入口，无需业务 Secret。模型凭据只配置给 Agent Service。
生产使用新 Durable schema，不兼容旧执行账本。数据库、对象和原 Vault 密钥一起备份。
此包提供安装输入，不代表镜像已发布或云服务已验收。详见 cloud-rocketmq.md。
