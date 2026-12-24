# Managed Agents Kubernetes installation

Version @SERVICE_VERSION@ from image repository @IMAGE_REPOSITORY@. Prepare PostgreSQL 17 with pgcrypto and RocketMQ 5 Cluster Proxy with three NORMAL topics (Turn dispatch, platform changes, session changes) and five LiteTopic parents. There is no Redis dependency.
Copy control.env.example, service.env.example, hands.env.example
and kubernetes-migration.env.example to private files and create a distinct Secret
for each of those roles. The public Service selects Gateway, which requires no application Secret. Connect Agent Service and Tool Worker to an existing Durable Runtime. Put only model connection metadata in the Agent Service Secret. Run managed Pi 1.10.0 Workers against the Runtime execution API with tenant- and route-scoped Pi tokens.

If supplying the Workers through this chart, use pi-worker.env.example to create the dedicated managed-pi Secret. Add `--set piWorker.enabled=true --set piWorker.image=REGISTRY/NAMESPACE/node-worker:TAG --set piWorker.existingSecret=managed-pi --set piWorker.replicas=2` to the second command. Supply the separately built Node Worker image containing Pi. Keep model credentials exclusively in the Pi Worker Secret. Before retiring an older engine, run `psql -X -v ON_ERROR_STOP=1 -f pi-drain.sql` on the Runtime database. Keep old Workers until all accepted commands, Turns, approvals and unresolved tools are settled.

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

按角色分别创建 Secret。先迁移，再授权，最后启动四个组件。Gateway 是唯一的对外入口，无需业务 Secret。Agent Service 与 Tool Worker 连接独立 Durable Runtime，模型凭据只给 Pi Worker。外部执行器必须使用 Pi 1.10.0 和限于租户及模型路由的专用令牌。由 Chart 部署时，按 pi-worker.env.example 创建独立 Secret，并在第二条命令追加上面的 piWorker 参数。
Use `--set managedAdmission=drain` on the current chart first and wait for every Agent Service replica to update. Run `psql -X -v ON_ERROR_STOP=1 -f pi-drain.sql` with read-only credentials on the Runtime store. Keep compatible Workers running until admissions, active Turns, approvals and unresolved tools reach zero for the affected versions. Keep admission paused during rollback to a compatible release. Restore `managedAdmission=active` after validation.

升级或回滚前在当前 Chart 设置 `--set managedAdmission=drain`，等待全部 Agent Service 副本切换后，在运行库执行 pi-drain.sql。确认受影响版本的已受理请求、Turn、审批与未知结果全部结清后，再停旧版 Worker。回滚使用兼容版本并保持排空，验证通过后设置 `managedAdmission=active`。
生产使用新 Durable schema，不兼容旧执行账本。数据库、对象和原 Vault 密钥一起备份。
此包提供安装输入，不代表镜像已发布或云服务已验收。详见 cloud-rocketmq.md。
