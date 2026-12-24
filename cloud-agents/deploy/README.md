# Managed Agents 部署

Gateway、Control Plane（含 Console）、Agent Service、Durable Runtime、Agent Worker、Tool Worker 分开部署。本地配置包含 PostgreSQL 17、RocketMQ 5、数据库初始化任务和测试模型。仅 Gateway 对外提供平台 API。

![托管服务与部署边界](../../docs/assets/cloud-zh.svg)

## 使用独立 Durable Runtime

本地按下方命令初始化。`init` 在 `local/.env.runtime` 生成平台签名密钥、两种 Worker 令牌和测试模型路由。`build` 同时构建平台和独立运行时镜像。`up` 加载 `runtime.yaml`，默认项目名是 `agentrt-independent`。请勿将密钥文件复制到其他环境。

独立部署时，先按 [Runtime 指南](../../runtime/README.md) 准备执行库和 Worker 身份，再配置以下连接。

1. Agent Service 使用 `MANAGED_AGENTS_RUNTIME_URL` 连接会话接口，`MANAGED_AGENTS_RUNTIME_KEY` 对应 Runtime 的 `AGENTRT_PLATFORM_KEY`。平台签名密钥至少 32 字节。
2. Agent Service 的 `MANAGED_DURABLE_MODEL_BINDINGS` 只声明连接信息。使用 `tools/runtime/model-routes.mjs` 计算路由。Agent Worker 通过 `AGENTRT_URL` 连接执行接口，令牌绑定租户、Harness 与模型路由。模型密钥只注入 Agent Worker，平台固定使用 `pi`。
3. Tool Worker 的 `MANAGED_AGENTS_RUNTIME_URL` 指向执行接口，`MANAGED_AGENTS_RUNTIME_HANDS_TOKEN` 对应 `hands` 身份，目标与 Agent Service 的 `MANAGED_AGENTS_RUNTIME_HANDS` 一致，默认 `managed-tools`。启动前核验使用单独的 `MANAGED_AGENTS_HANDS_TOKEN`。
4. 单一 Runtime 地址可同时提供会话与执行接口。拆分部署时，分别为平台和 Worker 指定 `AGENTRT_MODE=session`、`AGENTRT_MODE=worker` 对应的入口，两组服务连接同一执行库。基础 `compose.yaml` 适用于外接 Runtime，启动前请设置运行时地址并配置好对应的 Worker。

### 云端任务派发

通过 `AGENTRT_DISPATCH_CONCURRENCY` 限制每个 Runtime 的并发发布量。可选的 `AGENTRT_ADMIN_TOKEN` 和 `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` 用于[运行观测与单实例排空](../../docs/zh/cloud/operations.md)。

`runtime.yaml` 启用 Runtime 内置派发。Runtime 和 Pi Worker 通过 Node.js SDK 直连 RocketMQ，Hands Worker 通过 Java SDK 接入。Runtime 在进程内发布事务派发记录并消费 Hands 回执。执行接口仍用于校验授权、认领、续租和提交。详见 [RocketMQ 拓扑和恢复行为](../docs/cloud-rocketmq.md)。

如果使用外部 Runtime，设置 `AGENTRT_DISPATCH=rocketmq`，所有会写入状态的 Runtime 副本使用相同配置。为受管 `worker` 和 `hands` 身份添加 `"dispatch":"rocketmq"`。外部 HTTP Worker 使用独立凭据，不设置该字段。平台和 Worker 使用同一个 MQ 命名空间，每个独立部署使用不同的前缀。

- **Pi** 使用含 MQ 客户端的 `node-worker` 镜像。为专用 Secret 提供 `AGENTRT_ROCKETMQ`、`AGENTRT_URL`、`AGENTRT_TOKEN` 和模型连接。
- **Hands** 使用 `MANAGED_DURABLE_MQ_ENDPOINT`、`MANAGED_AGENTS_RUNTIME_URL` 和 `MANAGED_AGENTS_RUNTIME_HANDS_TOKEN`。目标默认是 `managed-tools`。修改目标时同时配置 Runtime 的 `AGENTRT_HANDS_TARGET`。
- **Runtime** 在 `all` 和 `worker` 模式下负责派发，`session` 副本只写入派发记录。Runtime 和 Pi 的 `AGENTRT_ROCKETMQ`、`AGENTRT_MQ_NAMESPACE`、`AGENTRT_ROCKETMQ_TLS` 应保持一致。每个命名空间绑定一个租户和一种 Harness。Runtime 按目标找到受管 Hands 的令牌，解密回执。轮换该令牌前请排空在途回执。
- **Helm** 外接启用内置派发的 Runtime。通过 `durable.mqNamespace`、`durable.mqTls` 统一配置前缀和 TLS。Pi 和 Runtime 可分别设置 `AGENTRT_MQ_ACCESS_KEY` 和 `AGENTRT_MQ_SECRET_KEY`，Hands 使用 `MANAGED_DURABLE_MQ_ACCESS_KEY` 和 `MANAGED_DURABLE_MQ_SECRET_KEY`。

### 受管 Pi 与扩容

平台发布时固定 Pi 1.10.0。Console 的行为设置和会话的 `executionResources` 可查看绑定。发布者选择业务模型、工具和资源。Agent Service 使用 Chat Completions 模型连接。若设置 `MANAGED_AGENTS_RUNTIME_HARNESS` 或 `MANAGED_AGENTS_RUNTIME_HARNESSES`，两者都只能是 `pi`。

Compose 默认启动两个同构副本。运行 `tools/managed-native.sh up -d --scale agent-worker=3` 可扩容。Worker 镜像须含对应 Pi SDK，启动时校验版本。Runtime 分配的 Worker 令牌只允许 `harnesses: ["pi"]` 和指定的租户、模型路由。工具执行与审批继续走 Runtime 和平台。

Helm 默认外接 Runtime 和 Worker。由 Chart 部署副本时，设置 `piWorker.enabled=true`、`piWorker.image`、`piWorker.existingSecret` 和 `piWorker.replicas`。专用 Secret 提供 `AGENTRT_URL`、`AGENTRT_TOKEN`、`AGENTRT_MODEL`、`OPENAI_BASE_URL` 和 `OPENAI_API_KEY`。使用本项目构建的 Node Worker 镜像，镜像中入口为 `/srv/agent-worker.mjs`。独立自建 Runtime 仍可接入其他 Harness。

### 验证与升级

1. 发布专用探针 Agent，只开放只读的 `read_resource`。在工作区发布名为 `review` 的 Skill，将唯一的非敏感标记放在文件最后一行。在仓库根目录设置 `AGENTRT_URL`、`AGENTRT_TOKEN`、`AGENTRT_PROBE_AGENT` 和 `AGENTRT_PROBE_MARKER`，运行 `tools/managed-native.sh check-pi`。非个人空间同时指定 `AGENTRT_TENANT`、`AGENTRT_NAMESPACE`。探针核验两次模型调用、工具完成及最终输出，成功后归档测试会话。此操作产生真实推理费用，适合上线验收，容器存活探针无需调用模型。
2. 本地构建后运行 `tools/managed-native.sh test-pi`，在隔离 Compose 项目验证双副本交接和工具恢复。设置 `AGENTRT_TEST_SUITE=1` 可追加客户端与控制面停机测试。显式运行 `tools/managed-native.sh test-pi-live` 通过 `DASHSCOPE_API_KEY` 验证真实 qwen4-max。项目结束时自动删除测试容器和卷。
3. 升级前备份执行库和平台库，按会话核查旧绑定、运行中的任务、排队和等待项。为历史绑定保留原镜像、原令牌和模型路由。新版只接收新 Pi 任务，旧会话可继续原请求、回执补交和审批。使用原请求号查证，不改写旧检查点。需要继续工作的用户重新发布 Agent 并创建新会话。
4. 旧任务、待处理审批和待核验工具全部归零后再停原执行器并撤销其令牌。回滚时停止新任务准入，保留状态库及各版本兼容执行器，禁止旧实现读取不兼容的新检查点。参见[平台接入契约与故障边界](../../docs/runtime/architecture.md)。

对运行库使用只读账号执行 `psql -X -v ON_ERROR_STOP=1 -f pi-drain.sql`。按租户和版本查看 `draining` 行。历史会话可以保留，`active_turns`、`approvals`、`in_flight_tools`、`unknown_results` 须全部为零。报告仅统计 Runtime 里的托管会话，还需单独核对平台中已受理但尚未转交 Runtime 的请求。对旧执行主体调用 `admin/drain` 前，先确保不再需要它认领恢复任务。新旧 Worker 应使用不同主体。若两个版本的 Pi 无法通过不同能力或路由隔离，先排空旧任务再滚动切换。

### 暂停准入与回滚

先升级 Runtime，再升级 Agent Service。Runtime 启动时创建团队任务预算表 `agentrt_task_budgets` 和分支关联表 `agentrt_task_members`。在执行库确认两张表都已创建。存量任务继续沿用原来的用量口径。若要回滚到不支持共享预算的 Runtime，须先排空已启用共享预算的团队任务。

在仓库根目录检查本地 Compose 配置，并开始排空当前实例。检查项包括托管租户的 Worker 身份、Pi 同构约束、副本数、模型路由、Hands 目标和密钥隔离。命令仅输出汇总信息。

```sh
tools/managed-native.sh check-pi-config
MANAGED_AGENTS_RUNTIME_ADMISSION=drain tools/managed-native.sh up -d --wait --no-deps agent-service
tools/managed-native.sh drain-status --local
```

开关在 Agent Service 启动时生效。等全部副本重启完成，再确认新建会话与提交新 Turn 返回 HTTP 503。已受理的请求、查询、审批和原请求号重试可继续处理。验证完成后运行 `MANAGED_AGENTS_RUNTIME_ADMISSION=active tools/managed-native.sh up -d --wait --no-deps agent-service` 恢复准入。

使用同构 Compose 部署时，将 `docker compose ... config --format json` 的输出直接传给 `tools/managed-native.sh check-pi-config --stdin`，避免把渲染后的密钥写入日志。使用 Helm 时，指定已安装的 Chart 和锁定镜像的配置文件。设置 `PGHOST`、`PGPORT`、`PGDATABASE`、`PGUSER` 指向 Runtime 数据库，用密码文件提供只读账号凭据。以下命令适用于支持准入开关的版本。

```sh
helm upgrade "$RELEASE" "$CURRENT_CHART" -n "$NS" -f "$CURRENT_VALUES" --set managedAdmission=drain --wait
tools/managed-native.sh drain-status
```

待受影响版本的任务全部结清，且平台已受理的请求均确认转交后，才更换镜像。回滚时也要核对 **current** 行。用待发布版本的 Chart 和配置执行同一条升级命令，保留 `drain`，再次核查存量。可在隔离的测试租户和开放准入的独立部署运行模型探针。通过后用目标版本和 `managedAdmission=active` 重新执行升级。验证失败时，先用上一个兼容版本的 Chart、固定镜像和配置恢复服务，保持 `managedAdmission=drain`，确认数据库和检查点兼容后才放开准入。旧版没有准入开关时，先在入口暂停新请求，继续允许回执和审批。保留所有数据卷，避免覆盖新版检查点。

## 平台变更推送与故障验证

先运行数据库迁移和 RocketMQ 初始化脚本，已有部署也需要新增 `<namespace>-platform-changes`（NORMAL）及 `<namespace>-platform-projection` 消费组。Control Plane 和 Agent Service 使用相同的 `MANAGED_DURABLE_MQ_NAMESPACE`、`MANAGED_DURABLE_MQ_ENDPOINT` 和内部签名密钥 `MANAGED_AGENTS_INTERNAL_TOKEN`。平台变更由控制面生产，Agent Service 消费。反向链路需要创建 `<namespace>-session-changes`（NORMAL）和 `<namespace>-session-index` 消费组，为 Agent Service 配置生产权限，为控制面配置消费权限。新服务启动前完成至 `0013_release_lookup` 的数据库迁移，保留用于解密执行配置的原 Vault 密钥。监控 `cp` 和 `rt` 下 `policy_change_outbox` 中尚未投递的记录，以及 `cp.policy_targets` 的过期续发任务。

只在独占的本地测试栈运行 `tools/managed-native.sh test-outage`。该命令会停止整个 Control Plane 超过 60 秒，检查已发布 Agent 首次开会话、并发创建、幂等重试、推理、审批和事件续读，然后恢复控制面，确认记忆写入和管理索引自动补齐。指定 `AGENTRT_TEST_RESTART=1` 还会在控制面停止期间重启 Agent Service。详见[授权和故障边界](../docs/durable-reconstruction.md)。

## 平台入口

浏览器、CLI、ACP 和 SDK 共用 `http://127.0.0.1:18080`。Compose 只发布 Gateway 端口，新部署用 `GATEWAY_PORT` 设置宿主机端口。升级时沿用旧配置的优先级，若同时设置 `CONTROL_PLANE_PUBLIC_PORT` 和 `GATEWAY_PORT`，前者生效。Helm 的 `-public` Service 保持原名称和端口，后端选择 Gateway。

Gateway 将页面、`/api/**`、`/hooks/**` 发往 `control-plane:8080`，将 `/v1/sessions` 及其子路径（含 SSE）直接发往 `agent-service:8084`。控制面的 `8081` 和 Agent Service 的 `9084` 保留给内部调用。外部请求不能访问 `/internal/**`、`/api/internal/**` 或 Worker 接口。升级时保留原项目名、环境文件和数据卷，一并更新 Control Plane 和 Gateway，让出原宿主机端口。

## 在 Agent Runtime 中运行本地平台

在 Agent Runtime 仓库根目录执行。准备 JDK 21、Maven、Go 1.26、Node.js 22、Docker Compose v2 和解压后的 RocketMQ 5.5.1 二进制包。按本机实际目录替换路径。若 Maven 仓库已有匹配的 AgentScope Java 2.1.0-SNAPSHOT 依赖，可跳过第一行。

```bash
make install
tools/managed-native.sh sdk "$HOME/agentscope-3/agentscope-java"
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
tools/managed-native.sh build
tools/managed-native.sh up -d --wait --wait-timeout 300
tools/managed-native.sh ps
tools/managed-native.sh sdk-info
```

打开 [控制台](http://127.0.0.1:18080)，使用 `admin` 和 `cloud-agents/deploy/local/.env` 中的 `CONTROL_PLANE_BOOTSTRAP_PASSWORD` 登录。`init` 会保留已有凭据。运行 `tools/managed-native.sh down` 停止平台并保留数据卷。

本地配置使用固定响应的模型（`default` 和 `fixture`）、测试 MCP 服务和 Hands 容器内的工作区，仅适合本机开发。可在此运行双端恢复验收。

```bash
(cd cloud-agents/control-plane/console && npx playwright install chromium)
tools/managed-native.sh test
```

**测试会创建资源并强制替换本地 Agent 容器，请在独占环境运行。** 两个浏览器上下文分别提交和审批任务。测试在 Hands 执行期间终止 Agent，验证新实例接续同一任务、工具只写入一次，再检查 Skill、MCP 和产物回读。

[控制台](http://127.0.0.1:18080/)和 [个人工作台](http://127.0.0.1:18080/personal) 共用一个前端、一个部署包和登录状态。旧链接 `/personal.html` 仍可打开。运行 `tools/managed-native.sh cli --help` 查看 CLI 用法，使用 `tools/managed-native.sh acp` 从编辑器接入。运行 `tools/managed-native.sh test-clients` 验证个人空间的多端协作。该测试会生成本地测试资源和会话。

`sdk` 记录源码提交与本次打包的各个 AgentScope 依赖的 SHA-256。存在清单时，`build` 会在制作镜像前检查服务包。`sdk-info` 校验运行中的 Agent Service 和 Tool Worker。更新 SDK 时请一起重建这两个服务。

在独立开发环境使用 `tools/managed-native.sh test-sharing` 验证角色隔离、撤权和本地模拟渠道。钉钉和飞书私聊的配对与操作见[共享会话](../docs/api-reference.md#共享会话)。

在 Agent Runtime 项目根目录运行 `tools/managed-native.sh test-tasks` 可以验证并行子任务、审批、后台汇报和触发器。仅在独占的本地环境使用 `AGENTRT_TEST_RESTART=1`，它会在审批等待期间重建 Agent Service 容器。

## 通用部署配置

本地 Compose 使用同一数据库账号，仅用于开发。生产环境使用独立 migration、control、service、hands 凭据。模型凭据只配置到 Agent Worker。`init-env.sh` 不覆盖已有 `.env`，启动/停止脚本不清空数据库和卷。

Agent Service 和 Hands 各副本为 Durable PostgreSQL 使用独立连接池。用 `MANAGED_DURABLE_JDBC_POOL_MAX_SIZE` 配置单副本最大连接数，Agent Service 和 Hands 的默认值分别为 32 和 64。用 `MANAGED_DURABLE_JDBC_POOL_ACQUIRE_TIMEOUT_MS` 配置借用连接的等待上限，默认 15000 毫秒，最小 250 毫秒。计算数据库连接预算时，将各组件最大连接数乘以各自的副本数，并计入 Control Plane 和管理连接。

`MANAGED_DURABLE_JDBC_SOCKET_TIMEOUT_SECONDS` 限制已借出的连接等待 PostgreSQL 响应的时间。`MANAGED_DURABLE_JDBC_IDLE_TRANSACTION_TIMEOUT_SECONDS` 限制 PostgreSQL 持有空闲事务的时间。这两项默认 10 秒，设 `0` 关闭对应超时。

推理并发由 Agent Worker 的实例和容量决定。Agent Service 的内部 HTTP 工作和 Tool Worker 的工具执行可独立扩容。

```sh
# From deploy/; credentials are generated once and preserved on subsequent calls.
./init-env.sh 2.1.0 registry.example.com/managed
# Fill .env: MQ gRPC endpoint, Runtime URL and model bindings, environment provider.
docker compose --env-file .env up -d --wait
```

```sh
# From repository root; build images without pushing (choose one local platform).
python3 cloud-agents/release/release.py images --version 2.1.0 \
  --repository registry.example.com/managed --platforms linux/arm64 --output /tmp/managed-images
```

源码方式构建镜像时，Maven 依赖须在容器的构建环境中可用。也可先把 AgentScope 制品安装到宿主 Maven 仓库，再从已构建的可执行 JAR 打包。以下命令在仓库根目录运行。

```sh
mvn -B -ntp -T1 clean verify
docker buildx build --platform linux/amd64 --load \
  -f cloud-agents/docker/Dockerfile.plane \
  --build-arg JAR_FILE=agent-service/target/managed-agents-agent-service-2.1.0-SNAPSHOT-exec.jar \
  -t registry.example.com/managed/managed-agents-agent-service:2.1.0 managed-agents
```

用各组件的可执行 JAR 路径替换 `JAR_FILE`。Control Plane 可使用 `Dockerfile.control` 从源码构建，或使用 `Dockerfile.go-plane` 打包 Linux 二进制和编译后的控制台。

模型别名目录示例

```json
{"default":{"provider":"openai","id":"MODEL_ID","api":"openai-completions","credentialEnv":"MANAGED_MODEL_API_KEY"}}
```

| Role | Ports | Credentials |
| --- | --- | --- |
| Gateway | 18080 public | none |
| Control Plane + Console | 8080 management, 8081 internal | cp/rt DB, signing key, internal token, Vault key, RocketMQ producer |
| Agent Service | 8084 session API, 9084 tool callbacks | platform DB, ObjectStore, MQ, Runtime signing key, internal tokens |
| Durable Runtime | 8100 internal | execution DB, platform signing key, Worker identities |
| Agent Worker | outbound | worker token, model credentials |
| Tool Worker | 8085 health | tool ledger, ObjectStore, Hands and Runtime tokens, Vault key, Sandbox credentials |

所有内部接口只暴露在受信服务网络，生产中为传输配置 TLS/服务网络隔离。文件对象的 adapter 是 database/file/s3/oss；Agent Service 与 Hands 必须配置同一个对象存储。Helm `durable.objects=file` 为两个角色挂载共同 RWX 对象卷。控制面工作区和产物使用 RWX；开发本地 Sandbox 仅在显式启用后使用共享 sandbox 卷。云环境无需本地 Sandbox 卷。单副本使用预建 RWO 磁盘时，在对应角色设置 `strategy.type=Recreate`。Hands 镜像为本地 Sandbox 提供 Python 3。

Kubernetes 使用各角色 `.env.example` 创建私有 Secret，不能给所有角色注入同一全量 Secret。先运行 `schema.only=true` 的迁移 Job，再以 schema owner 执行 `postgres-roles.sh`，最后启动业务副本；示例需要 psql 17，密码通过环境读取，不打印。各服务默认不建表。首次创建 schema 见 postgres-init.sql。已删除旧 portal/dp/ma schema 和旧执行 Topic 的自动兼容；此分支用于新的运行数据库。

`durable.mqNamespace` 指定 Helm 的 MQ 拓扑前缀。自建 RocketMQ 使用 `managed-mq-init.sh` 创建六条父 Topic 和对应消费组。阿里云托管环境须核实实例支持 LiteTopic 及 Durable 所需的通配消费语义，再上线。数据库、对象、Sandbox 身份记录及原 Vault 密钥应一起保留。Agent Service 重启期间，Hands 继续跟踪工具。新实例通过持久化记录接续原任务。删除 Session 会等取消收敛后清理 Sandbox，账本与对象记录仍保留。

[MQ](../docs/cloud-rocketmq.md) · [Architecture](../docs/durable-reconstruction.md)

## 团队验证和离线部署

在 Agent Runtime 根目录使用本地测试栈执行 `tools/managed-native.sh test-team`。仅在独占的本地环境执行 `AGENTRT_TEST_TEAM_FAULTS=1 tools/managed-native.sh test-team`，会替换 Agent Service 和 Hands 容器，模拟回执丢失与请求未送达。无需外部账号。

安装依赖并准备 SDK 与 RocketMQ 后，运行 `tools/managed-native.sh release 新目录` 完成构建、检查和打包，或用 `tools/managed-native.sh bundle 新目录` 打包已有镜像。在相同架构的机器上进入发行目录，运行 `./run.py verify` 和 `./run.py up`。需要 Docker Compose、Python 3、Bash 与 OpenSSL。CLI 和 ACP 使用 Node.js 22。发行目录中的 CLI 随附设备端 Pi 依赖。将完整的 `cli/` 目录复制到同系统、同架构的设备时请保留符号链接，设备无需安装 pnpm。配对、读取工具和推理仍需要连接相应服务。离线平台默认地址为 127.0.0.1:18081。请保护首次生成的 `local/.env`。开发机可用 `tools/managed-native.sh test-bundle /绝对路径` 验证运行中的离线环境。`./run.py down` 停止服务，保留数据卷。切换版本前须验证存储兼容性。
