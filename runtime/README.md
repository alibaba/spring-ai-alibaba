# Durable Runtime

[快速开始](../docs/zh/quick-start.md) · [架构详解](../docs/runtime/architecture.md) · [接入与恢复范围](../docs/runtime/compatibility.md) · [English](../docs/en/runtime/architecture.md)

**Runtime 为每次受理的请求保存独立于进程的执行进度。** 客户端提交请求后获得 Turn 回执。兼容的 Worker 认领它，按步骤提交模型输入、决策、工具结果和应用状态。实例更换后，接手者从最近一次提交继续。

![会话、执行、共享存储与 Worker](../docs/assets/runtime-zh.svg)

## 内核边界

| 包 | 负责的事情 | 开始阅读 |
| --- | --- | --- |
| [core](core/README.md) | Durable Session 和 Durable Execution 的事务边界、状态机和恢复 | [统一入口](core/src/index.ts) |
| [protocol](protocol/README.md) | `agentrt.v1` 类型、操作和错误结构 | [OpenAPI](protocol/openapi.json) |
| [server](server/README.md) | 鉴权、HTTP、SSE、调度、实例观测和管理接口 | [服务组装](server/src/host.ts) |
| [storage](storage/README.md) | SQLite、PostgreSQL、产物存储与跨副本通知 | [数据库适配](storage/src/index.ts) |
| [connectors](connectors/README.md) | 直接对接已有异步服务与 MCP 工具 | [JobConnector](connectors/src/index.ts) |
| [rocketmq](rocketmq/README.md) | 云端消息收发与 LiteTopic 订阅 | [消息客户端](rocketmq/src/index.ts) |

会话和执行共享事务存储。部署时可以合并，也可以将 `AGENTRT_MODE=session` 与 `worker` 分开扩容。后者提供执行接口与后台调度，仍需另行提供运行 Harness 的 [Agent Worker](../workers/agent/README.md)。本机组装方式见 [App Server](../app-server/README.md)。

## 选择派发方式

[运行观测与单实例排空](../docs/zh/cloud/operations.md)介绍如何通过 `/ops` 查看实例负载、任务进度和同一 Turn 的恢复记录。自建 Runtime 可在配置的 `tokens` 中使用独立的租户管理员身份。

| 运行位置 | 空闲时如何等待 | 收到任务后 |
| --- | --- | --- |
| 本地 App Server 的 `embedded` Worker | 在进程内等待事务提交或下一次到期 | 直接调用同一套执行接口，不经过 HTTP |
| 自建、远程 Worker 和外部设备 | 通过 HTTP 长轮询 `worker/claim` 或 `execution/claim` | 有任务时立即返回，超时后重新发起 |
| Cloud Agents | Runtime 内置派发，Pi 通过 Node.js SDK 直连 RocketMQ，Hands 使用 Java SDK。LiteTopic 按实例或工具执行 ID 路由 | 用消息中的 `dispatchId` 和任务标识定向认领 |

三种方式共用 `agentrt.v1`。Agent 用 `runId` 和 `epoch` 续租、提交，Hands 用 `executionId` 和 `iteration` 回报，重复回执沿用 `receiptId`。MQ 消息只提供派发信息，执行权由 Runtime 授予。详见[云端拓扑与部署](../cloud-agents/docs/cloud-rocketmq.md)。

![Runtime 内置派发，Pi 和 Hands 分别接收通知并通过执行 API 取得执行权](../docs/assets/dispatch-zh.svg)

普通 Topic 分配新工作。LiteTopic 将运行中的控制信号送往持有租约的实例，将工具命令和结果按执行号关联。这里的消息与客户端订阅的 SSE 事件用途不同，详见[派发协议](../docs/zh/runtime/dispatch.md)。

## 本地运行

从源码构建 App Server 需要 Node.js 22.19+ 和 pnpm 11.22。在仓库根目录执行下列命令即可运行本地演示。首次启动会在 `.agentrt/local.env` 生成各角色的凭据，请妥善保管。默认会话保存在 `.agentrt/runtime.db`。

```sh
pnpm install --frozen-lockfile
pnpm run build
export PATH="$PWD/bin:$PATH"
agentrt serve
```

`serve` 在一个 Node.js 进程内启动 HTTP/SSE 接口、Session、Execution、TypeScript Worker、SQLite 和本地模拟模型及工具服务。API 默认监听 `127.0.0.1:8100`。源码的 `tools/runtime/local.sh` 和解压后的 `./start.sh` 启动同样的演示。使用 `tools/runtime/release.sh --app-only` 可生成无需 JDK、Maven 或外部数据库的发行包，位置为 `.artifacts/release-agentrt-app/`。

要使用真实模型，将 `OPENAI_API_KEY` 通过环境变量注入，再启动 `server`。关闭终端客户端不影响服务执行。重新启动时使用相同的 `AGENTRT_APP_HOME`、数据库及兼容的 Harness，即可继续处理原会话。外部服务、工具和 MCP 进程有各自的生命周期。

```sh
export OPENAI_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
export AGENTRT_MODEL=qwen4-max
agentrt server --harness typescript --mode embedded
```

两种服务共用 `agentrt` 和 `agentrt-acp`。另开终端，进入源码根目录或发行包解压目录。

```sh
export PATH="$PWD/bin:$PATH"
. .agentrt/local.env
export AGENTRT_TOKEN
export AGENTRT_HOME="$PWD/.agentrt/client"
agentrt connect local
agentrt new "我的工作"
agentrt send "处理任务" --request task-001
agentrt status
agentrt watch
```

`watch` 退出后任务仍会继续。使用 `open <sessionId>` 可以重新打开原会话。相同请求号可用于查询重复提交的结果。`node bin/exercise.mjs`（源码中为 `node tools/runtime/exercise.mjs`）可在隔离的临时数据库上演练工具回执丢失和 JVM 更换。该 JVM 演练需完整发行包及 JDK。

### 本地工作区与 Web Chat

浏览器打开 `http://127.0.0.1:8100/`，输入 `.agentrt/local.env` 中的 `AGENTRT_TOKEN`。登录后可新建会话，或选择 CLI 创建的会话。点击“复制链接”分享会话地址。每个参与者使用自己的令牌，链接本身不授予权限。页面只在内存中保留令牌。

内置账号 `developer` 可以在会话中给 `reviewer` 分配旁观、协作或审批权限。第二个浏览器或 CLI 使用 `AGENTRT_REVIEW_TOKEN` 加入。旁观者能读进度，协作者能提交、追加指令和取消任务，审批者能检查参数并决定是否执行。移除成员后不能继续读取。更多成员可通过 `AGENTRT_CONFIG` 配置独立的 user 凭据。用户的 `agentIds` 限定可新建会话的 Agent，空列表表示只能加入已分享的会话。

Web Chat、CLI 与 SDK 共享同一个 Session。页面从快照加载当前状态，随后订阅 SSE，断线后按游标续读。临时预览可能丢失。补充指令在下次推理前生效，有编辑权限的成员可以看到尚未读取的指令。切换设备时保留相同的会话地址即可。跨设备访问应使用可信的 HTTPS 入口保护令牌，服务默认只监听本机。

在上面的模型环境变量基础上，给内置 Agent 显式绑定一个可信项目目录。服务数据目录应放在工作区之外。

```sh
export AGENTRT_APP_HOME="$HOME/.agentrt-project"
agentrt server --harness pi --workspace /path/to/project
```

| 工具 | 运行条件 |
| --- | --- |
| `read`、`ls`、`find`、`grep` | 启用工作区即可使用。文件读取限 1 MiB，搜索调用系统的 `/usr/bin/grep` |
| `write`、`edit` | 每次执行前在会话中审批。进程在写入后丢失回执时，应先核对文件现状 |
| `bash` | 额外指定 `--allow-shell`，每条命令单独审批。命令以服务账号权限在宿主机运行，可访问工作区之外的资源 |

`AGENTRT_WORKSPACE` 和 `AGENTRT_ALLOW_SHELL=true` 分别对应上述两个选项。TypeScript、Pi 和 Codex 均可使用这些工具。默认配置不开放宿主文件和命令。绑定会固定工作区的规范路径，重启时需保持路径和文件可用。外置 Worker 也需要能访问相同目录。不同租户或不可信项目请使用隔离的 Sandbox 与独立 Hands Worker。自定义 Agent 配置和演示模式保留各自声明的工具集。

Pi 在首次准备推理时保存项目根目录的 `AGENTS.md`、`.pi/prompts/*.md`、`.pi/skills/<名称>/SKILL.md` 与 `.agents/skills/<名称>/SKILL.md`，总计最多 256 KiB。可使用 `/模板名 参数` 和 `/skill:名称 任务`。新建会话会加载更新后的项目指引。不会自动加载本机登录信息、可执行扩展或用户历史。

Codex 使用独立进程。Runtime 在模型步骤提交时保存原生 Thread 的标识和压缩记录，接管时用 `thread/resume` 重开同一线程。一次推理返回的多项工具调用按批次持久化，支持外部工具并行、乱序完成，按原顺序回填。进程内工具逐项执行。检查点覆盖已提交的步骤，推理途中崩溃时会重试未提交的步骤。请在接管实例上使用相同版本的 Codex。

## Worker 部署与 Harness

同一套 `agentrt.v1` 接口支持三种运行方式。Worker 按租户、模型路由、Harness 和状态版本认领任务。切换 Worker 运行方式可保留原检查点，切换 Harness 需要兼容的状态格式或新建会话。

| `--mode` | 谁启动 Worker | 支持范围 |
| --- | --- | --- |
| `embedded` | App Server 直接加载 Handler，在进程内调用执行接口 | `typescript`、`pi`，默认各 4 个并发槽位 |
| `subprocess` | App Server 启动本机 Worker，退出后按退避策略重启 | `typescript`、`pi`、`codex`、`spring-ai`、`agentscope` |
| `remote` | 运维方独立启动，Worker 主动连接执行接口 | 任何实现 Worker 协议的宿主 |

在解压目录中运行 `agentrt server --harness pi` 可直接加载 Pi Coding Agent SDK。使用 Codex 时，安装支持动态工具的 `codex app-server`，将 `OPENAI_BASE_URL` 和 `AGENTRT_MODEL` 指向支持 Responses API 的服务和模型，然后执行 `agentrt server --harness codex`。可用 `AGENTRT_CODEX_BIN` 指定二进制路径。Java 子进程需要 JDK 和相应 Worker JAR，使用完整发行包。待审批的任务只持有持久记录，不占用推理进程。

设置 `AGENTRT_WORKERS` 可同时启动多个池，第一项是默认 Agent 使用的 Harness。该配置优先于单一模式参数。使用内置配置时，还可以按同名 Agent 进入指定池，例如 `agentrt --agent pi new`。以下三种角色共享同一个 Session API。

```sh
export AGENTRT_WORKERS='[{"harness":"typescript","mode":"embedded","concurrency":4},{"harness":"pi","mode":"subprocess"},{"harness":"spring-ai","mode":"remote"}]'
agentrt server
```

远程池需要另行启动对应 Worker。以独立部署的 Pi 为例，设置 `AGENTRT_URL`、模型环境变量及专用 Worker 令牌后执行下列命令。只将 `AGENTRT_WORKER_TOKEN` 交给 Worker。使用自定义 `AGENTRT_CONFIG` 时，按池通过 `tokenEnv` 指定令牌环境变量名，并在 `agents` 中配置对应的 `harness` 与 `stateVersion`。跨主机访问需配置监听地址和受保护的网络入口。

```sh
AGENTRT_TOKEN="$AGENTRT_WORKER_TOKEN" AGENTRT_HARNESS=pi node bin/agent-worker.mjs
```

## 会话与执行

Durable Session 提供会话、历史消息、快照与事件。Durable Execution 负责调度、模型与工具步骤、等待和恢复。两者默认在同一进程中，按 `AGENTRT_MODE=session` 和 `AGENTRT_MODE=worker` 部署时共享同一个 PostgreSQL 数据库。

### 按 Agent 接口创建会话

自建应用可用 `forAgent` 绑定已发布的 Agent 版本。TypeScript 从公开接口生成可选的 Handler 名称，客户端只需要标识、版本和 Handler 声明。指令、凭据和工具配置保留在服务端。

```ts
const reviews = client.forAgent({
  id: "reviews",
  version: "v1",
  handlers: { review: { concurrency: "queue" } },
});
const session = await reviews.createSession();
await session.submit("审阅这份材料", { handler: "review" });
```

发布 v2 后，已创建的会话继续使用 v1，应用可用 `reviews.open(sessionId)` 接续。新建会话要与当前发布版本匹配。若用 v2 接口向 v1 会话提交请求，Runtime 返回 `CONFLICT`。线上切换期间需保留能处理旧定义和状态版本的 Worker。

### 用函数组织多个可恢复步骤

通过 [Java 和 TypeScript 直接编排](../docs/runtime/programs.md)，可以把 Activity、并行工具、信号、定时器和模型推理写在同一个处理中。接管时 SDK 复用已完成操作的结果，并校验步骤名称、顺序和输入。多 Agent 应用按 Agent 标识与版本认领任务。

## 查回未确认的请求

自建应用可在提交前生成并保存 `requestId`。请求超时后从同一个 Session 和 Thread 查询，收到回执就沿用原 Turn。暂时查不到时仍使用原请求号和相同载荷重试。`maxModelCalls` 计入模型重试，取值为 1 到 1000。

```ts
const requestId = crypto.randomUUID();
const command = { requestId, maxModelCalls: 8 };
await session.submit("整理本次讨论", command);

// 同一用户可以在另一个客户端查询。
const receipt = await client.open(session.sessionId).receipt(requestId);
if (receipt.found) console.log(receipt.result.turnId);
```

Java 客户端对应 `session.submit(requestId, input, 8)` 和 `session.receipt(requestId)`。Managed Agents 用户继续使用平台 SDK。`session.view()` 和 `session.snapshot()` 中的 `executionEngine` 标识执行协议 `agentrt.v1`。

## 读取历史与选择恢复位置

进程退出后，Worker 会自动接管尚未完成的 Turn。只有希望从此前的进度继续时才需要显式选择检查点。下面的操作使用独立 Runtime 的 TypeScript SDK。

```ts
const page = await session.history({ limit: 50 });
console.log(page.items);
const { items, headPosition } = await session.checkpoints();
if (items.length > 1) {
  const position = items[0].position;
  // 另开一条分支，保留原 Thread 的进度。
  await session.thread("branch", "main", position);
  // 若希望同时恢复原 Thread，须带上刚读到的当前版本。
  const requestId = crypto.randomUUID();
  await session.restore(position, headPosition, { requestId });
}
```

`history()` 返回消息，`events()` 返回已提交事件。两类游标分别保存。Java SDK 提供同名的 `history`、`events`、`checkpoints` 和 `restore` 方法。CLI 对应 `history`、`events`、`checkpoints`、`fork <name> [position]` 和 `restore <position> <expectedPosition>`。

恢复只接受空闲会话中定义相符的检查点，保留历史消息和已经发生的外部操作。保存请求号，超时后用原请求号和相同参数重试。若版本冲突，重新读取检查点后再确认要恢复的位置。

### 并发订阅与长会话恢复

![两个副本共享持久化事件，客户端独立续读](../docs/assets/subscriptions-zh.svg)

同一副本合并同租户、同会话、同 Thread 范围、同游标和页大小的并发读取。读取时校验成员权限。不同终端分别持有游标和写入进度。SSE 写入持续阻塞 15 秒时，Runtime 释放该连接。每个事件页的载荷预算为 512 KiB，单条超出预算的事件仍整条发送。

PostgreSQL 部署通过 `LISTEN/NOTIFY` 通知其他副本读取新进度。通知只含唤醒标识，事件以数据库提交结果为准。通知丢失时订阅会定时补读。同一集群的副本可以配置相同的 `AGENTRT_PREVIEW_KEY`（至少 32 个字符）启用加密的跨副本实时预览。预览按会话保留最近 2 秒内最多 64 条，每副本合计最多 512 条，预览不推进已提交游标。

使用 `watch({fromSnapshot: true, includeMessages: true, windowSize: 40})` 恢复最近 40 轮和之前未结束的任务。历史翻页和实时订阅分别使用 `historyCursor`、`cursor`，详见[订阅指南](../docs/zh/sdk/events.md)。在 `/metrics` 对比 `session_readers_total` 和 `session_page_reads_total`，可观察读取合并效果。`session_slow_disconnects_total` 记录写入超时断开的订阅数。

## 连接 Managed Agents

客户端继续使用 Gateway 和平台 SDK。Agent Service 通过签名请求创建独立会话。Runtime 从 `AGENTRT_CONFIG` 指向的 JSON 文件加载 Worker 身份。平台签名密钥、Agent Worker 令牌和 Tool Worker 令牌分别配置。下面的命令从仓库根目录执行，输出每个模型连接的路由摘要。

```sh
node --env-file=cloud-agents/deploy/local/.env tools/runtime/model-routes.mjs
```

将示例中的令牌键替换为各自生成的随机值，将路由替换为上面输出的摘要。生产环境使用对应部署的 `MANAGED_DURABLE_MODEL_BINDINGS`。同一租户需要多个模型连接时，按连接分别配置 Worker 和凭据。

```json
{
  "agents": [],
  "tokens": {
    "<agent-worker-token>": {
      "tenant": "default", "kind": "worker", "subject": "agent-pool",
      "harnesses": ["pi"], "modelRoutes": ["<model-route>"]
    },
    "<tool-worker-token>": {
      "tenant": "default", "kind": "hands", "subject": "tool-pool",
      "target": "managed-tools"
    }
  }
}
```

- 平台固定部署 Pi Worker。按冻结的模型连接设置 `AGENTRT_URL`、`AGENTRT_TOKEN`、`AGENTRT_MODEL`、`OPENAI_BASE_URL`（含 `/v1`）和 `OPENAI_API_KEY`。每个 Worker 仅认领授权的模型路由。未设置 `modelRoutes` 的 Worker 只认领无路由的任务。
- 自建应用可以独立运行 Spring AI、AgentScope、TypeScript、Codex 或 Pi Worker。请按[框架接入说明](../docs/runtime/agents.md)为自建应用配置对应的 Agent 定义、Worker 身份和状态版本。平台发布的 Agent 使用 Pi 检查点。
- 如需 MCP 或 Sandbox，按[部署指南](../cloud-agents/deploy/README.md)启用平台 Tool Worker。它使用专用的 `MANAGED_AGENTS_RUNTIME_HANDS_TOKEN`。记忆和发布文件读取直接由 Agent Service 回调处理。

## 多端协作与诊断

平台 SDK 使用 Gateway 地址。用户看到的 `runId` 在任务重启后保持不变。执行详情中各次尝试的 `runId` 标识独立 Runtime 的实际执行实例。调用 `session.run(runId)` 可以沿 `stepId`、`operationId` 和 `attemptId` 找到某次模型调用或工具操作。Console 中选择任务并打开 **Execution details** 可查看相同记录。

```ts
const page = await session.listRuns();
const queued = page.items.find(item => item.status === "QUEUED");
if (queued) {
  await session.editQueued(queued.runId, queued.inputRevision, "更新后的要求");
}
const latest = await session.history(undefined, 50, "backward");
```

队列修改只对尚未认领且属于当前作者的输入生效。请求与认领并发时，以服务端返回为准。版本冲突后须重新读取当前输入。`withdrawQueued` 撤回排队消息，`withdraw` 撤回尚未消费的信号。`cancelBatch` 在一个 Thread 内批量取消。使用 `jobs` 和 `controlJob` 管理 Runtime 委派任务，跨会话的平台子任务由 `taskTree` 和团队授权接口管理。

使用 CLI 时，在已打开的会话中执行 `turn TURN`、`jobs PARENT`、`edit-queued TURN REVISION TEXT` 或 `history backward`。ACP 的 `_managed/run`、`_managed/jobs`、`_managed/usage` 读取同一组记录。私有会话的登录所有者可通过 `evaluation TURN` 导出成功任务的输入、期望输出及操作元数据。导出文件含业务文本，分享前应检查内容并按需脱敏。

独立 Runtime SDK 直接调用 `session.consume` 与 `session.ack` 确认可靠订阅，控制台及普通客户端用 `watch` 观察任务。更详细的调度、阶段回执、等待与恢复规则见[架构说明](../docs/runtime/architecture.md)。

## 验证与部署

在源码目录构建后运行 `node --test --test-concurrency=1 tests/runtime/deploy/app-server.mjs tests/runtime/deploy/workspace.mjs tests/runtime/deploy/codex.mjs`。Codex 测试需要本机二进制，可通过 `AGENTRT_CODEX_BIN` 指定。安装 Managed Agents Console 的开发依赖和 Playwright Chromium 后，运行 `node --test tests/runtime/deploy/chat.mjs` 验证两个独立浏览器的协作。

Runtime 在接收请求前初始化存储。若 PostgreSQL 仍在启动、入口指向备库或网络暂时不可用，进程按 0.5、1、2、4 秒的间隔最多重试四次。密码或表结构错误会直接导致启动失败。Helm Chart 的启动探针为存储初始化预留 90 秒。

**主备切换时，Session 和 Execution 都要使用同一个 PostgreSQL 写入地址。** 数据库或部署平台负责隔离旧主库、提升备库并切换写入地址。连接到只读备库时，`/healthz` 保持正常，`/readyz` 和依赖数据库的请求返回 `503 UNAVAILABLE`。Runtime 丢弃这条连接，避免用可能滞后的数据判断访问权限和请求是否受理。

切换完成后，客户端用原请求号查询回执。已受理的请求继续观察原 Turn。确认未受理后再以原请求号提交。Runtime 不会自动重放业务事务。若要求切换后保留所有已确认的写入，需配置能提供这一保证的复制和故障切换策略。异步复制发生数据丢失时，需要额外核对工具执行记录。

`tools/runtime/acceptance.sh` 运行构建、协议验证、恢复探测和端到端测试，需要 Docker Compose 和 Helm。`tools/runtime/release.sh` 生成本地发行包。轻量包使用 `--app-only`，提供本地 App Server、CLI、ACP、Pi 扩展和 MCP 委派工具。完整包还包含 Spring AI 与 AgentScope Starter、Java Hands SDK 和示例。设置 `MANAGED_AGENTSCOPE_WORKER=true` 可为自建应用额外打包依赖 AgentScope Java 快照的独立 Worker。Cloud Agents 仍固定使用 Pi。发行包内可运行 `node bin/model-routes.mjs` 计算路由，使用 `lib/` 下的 Worker JAR 启动实例。`tools/runtime/images.sh` 构建 Runtime 和 Worker 镜像。Compose 和 Helm 配置位于 `deploy/`。协议及适配边界见 [兼容性说明](../docs/runtime/compatibility.md)。
