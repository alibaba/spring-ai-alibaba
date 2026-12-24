# Managed Agents 发布工具

[English](README.md)

## 本地验证和打包

从仓库根目录运行。先在 `.venv` 安装 Python SDK 的 dev 依赖及本目录
`requirements.txt`。Java 构建需要根 README 中说明的兼容 AgentScope Java
二进制依赖。

```bash
.venv/bin/python cloud-agents/release/release.py verify

.venv/bin/python cloud-agents/release/release.py package \
  --version RELEASE_VERSION --repository REGISTRY/NAMESPACE \
  --platforms linux/amd64,linux/arm64,darwin/amd64,darwin/arm64 \
  --output cloud-agents/release/dist/RELEASE_VERSION
```

`--distributions-only` 跳过 SDK 包；本地冒烟候选可只选
`--platforms darwin/arm64`。输出目录不能已存在。产物包括 Compose、Kubernetes、
Helm、CLI/Runtime Host 归档、`release-manifest.json` 与 `SHA256SUMS`，完整
打包还包含 SDK 分发包。清单记录当前工作区是否干净，不代表镜像或包已发布。

四个镜像名称为 `managed-agents-gateway`、`managed-agents-control-plane`、`managed-agents-agent-service` 和 `managed-agents-tool-worker`。`images` 从当前仓库构建镜像，`--push` 才执行推送。
镜像仓库必须填写实际 hostname/namespace。

Durable Runtime 和带 Pi 的 Node Worker 镜像由仓库根目录的 `tools/runtime/images.sh` 独立构建。发行清单记录 `managedEngine`。Compose 归档包含 `runtime.yaml`，Kubernetes 归档和 Compose 都提供独立的 Pi 凭据模板和 `pi-drain.sql`。上线前核对镜像中的 Pi SDK 版本。

## SDK 与发布目标

Java 为 `com.alibaba.agentrt:agent-sdk`；Python 为
`managed-agents-sdk`（`import managed_agents`）；DSH 为
`@ma/managed-agents-dsh`。项目 `revision` 与外部库 `agentscope.version`
独立。发布前需要配置 Maven、PyPI 和 npm 的发布权限。
不要把可执行 Java 服务当作 SDK 依赖发布。

可选 GitHub Release 辅助功能要求显式设置 `GH_REPO`。源发布分支默认 `master`，
可用 `MANAGED_AGENTS_RELEASE_BRANCH` 调整。
Go 子模块 tag 前缀为 `cloud-agents/control-plane/v`，需与新 module 和
实际发布源码对应。

可选 GitHub Helm 同步功能不再带旧账户默认值，必须设置
`MANAGED_AGENTS_GITHUB_REPOSITORY`、`MANAGED_AGENTS_HELM_GITHUB_REPOSITORY`
和 `MANAGED_AGENTS_HELM_URL`，缺少配置时在访问外部仓库前停止。

`homebrew/managed-agents-cli.rb.in` 为模板。发布时根据实际归档填入版本、下载
地址和四个平台的 SHA-256，再放到目标 tap；不沿用旧项目的校验值。

升级前请参阅[包名与升级](../README_zh.md#包名与升级)。数据库 schema、表名和 MQ Topic、消费组保持不变。
