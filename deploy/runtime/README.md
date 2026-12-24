# 独立 Runtime 部署

在开发机运行单进程服务，使用 [App Server](../../app-server/README.md)。本目录将 Runtime、数据库和 Worker 分开部署。需要资源管理与统一身份时，使用 [Cloud Agents 部署](../../cloud-agents/deploy/README.md)。

![部署入口和数据归属](../../docs/assets/architecture-zh.svg)

## 在本机验证共享服务

从仓库根目录完成 Node.js 构建，准备 Docker Compose v2、空闲的 8100 端口和未初始化的 `.agentrt` 配置路径。生成器独占创建配置，保留已有服务的数据和凭据。

```bash
JOB_URL=http://fixture:9401/jobs node tools/runtime/config.mjs
docker compose --env-file .agentrt/local.env -f deploy/runtime/compose.yaml up -d --build --wait
curl -fsS http://127.0.0.1:8100/readyz
```

[Compose 配置](compose.yaml) 使用 PostgreSQL、演示服务、Runtime 和独立的 Spring AI Worker。客户端通过 `local` 模式直连 HTTP API。停止服务并保留卷时运行 `docker compose --env-file .agentrt/local.env -f deploy/runtime/compose.yaml down`。

## 部署与接管

- [Helm](helm/) 适合按服务角色配置副本。`AGENTRT_MODE=all` 合并接口，也可分别使用 `session` 与 `worker`，共享数据库写入地址。Worker 仍需单独启动。
- 仅向授权客户端开放会话入口，隔离 Worker 与管理凭据。模型密钥交给执行环境。
- 从旧副本切到新副本前，核对状态版本、模型路由、工作区挂载和工具执行记录。等旧实例排空后再关闭。接管验证应检查 Turn ID 和实际外部效果。

[中文部署指南](../../docs/zh/runtime/deployment.md) · [English](../../docs/en/runtime/deployment.md)
