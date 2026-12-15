# 独立 Durable Runtime

Managed Agents 的私有会话、协作会话和子任务共用独立的 TypeScript Runtime。Runtime 与 Harness Adapter 也可独立接入其他应用。

查看[架构与恢复语义](docs/architecture.md)、[当前适配范围](docs/compatibility.md)和[目标架构与能力路线](docs/architecture.md#目标架构与能力路线)。

在仓库根目录执行 `runtime/tools/test-managed.sh` 可验证平台接入，以及 Spring AI、TypeScript 和 AgentScope 两种接入方式在 Worker 替换后回填并行工具结果的行为。构建本地平台镜像并初始化环境后，`node runtime/tests/managed-gateway.mjs` 在隔离的 Compose 项目中验证共享会话、子任务审批、Worker 替换和服务中断。

| 目录 | 职责 |
| --- | --- |
| `protocol/`、`conformance/` | `saa.v1` 接口、事件与契约验证 |
| `server/`、`core/`、`storage/`、`connectors/` | 服务入口、执行和恢复、状态存储、外部工具接入 |
| `app-server/` | 单进程服务、Worker 进程管理、Pi 和 Codex 推理适配 |
| `java/` | Java SDK、Spring AI / AgentScope 适配、Worker、RocketMQ 接入 |
| `sdk/`、`workers/`、`adapters/` | TypeScript SDK、Harness 与 Hands 执行器、第三方工具适配 |
| `clients/`、`examples/` | 使用独立协议的 CLI、ACP 和示例 |
| `tools/`、`deploy/`、`tests/` | 构建、启动、分发、Compose、Helm 和验证 |

## 本地运行

从源码构建 App Server 需要 Node.js 22.19+ 和 pnpm 11.22。在 `runtime/` 目录执行下列命令即可运行本地演示。首次启动会在 `.saa/local.env` 生成各角色的凭据，请妥善保管。默认会话保存在 `.saa/runtime.db`。

```sh
make install
make ts
node clients/cli/dist/index.js serve
```

`serve` 在一个 Node.js 进程内启动 HTTP/SSE 接口、Session、Execution、TypeScript Worker、SQLite 和本地模拟模型及工具服务。API 默认监听 `127.0.0.1:8100`。源码的 `tools/local.sh` 和解压后的 `./start.sh` 启动同样的演示。使用 `tools/release.sh --app-only` 可生成无需 JDK、Maven 或外部数据库的发行包，位置为 `.artifacts/release-saa-app/`。

要使用真实模型，将 `OPENAI_API_KEY` 通过环境变量注入，再启动 `server`。关闭终端客户端不影响服务执行。重新启动时使用相同的 `SAA_APP_HOME`、数据库及兼容的 Harness，即可继续处理原会话。外部服务、工具和 MCP 进程有各自的生命周期。

```sh
export OPENAI_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
export SAA_MODEL=qwen4-max
node clients/cli/dist/index.js server --harness typescript --mode embedded
```

独立客户端包提供 `saa-runtime` 和 `saa-runtime-acp` 两个命令。主线客户端继续使用 `saa` 和 `saa-acp`。从第二个终端进入同一目录。源码模式把下方 `node bin/saa.mjs` 换成 `node clients/cli/dist/index.js`。

```sh
. .saa/local.env
export SAA_TOKEN
export SAA_HOME="$PWD/.saa/client"
node bin/saa.mjs new "我的工作"
node bin/saa.mjs send "处理任务" --request task-001
node bin/saa.mjs status
node bin/saa.mjs watch
```

`watch` 退出后任务仍会继续。使用 `open <sessionId>` 可以重新打开原会话。相同请求号可用于查询重复提交的结果。`node bin/exercise.mjs`（源码中为 `node tools/exercise.mjs`）可在隔离的临时数据库上演练工具回执丢失和 JVM 更换。该 JVM 演练需完整发行包及 JDK。

### 本地工作区与 Web Chat

浏览器打开 `http://127.0.0.1:8100/`，输入 `.saa/local.env` 中的 `SAA_TOKEN`。登录后可新建会话，或选择 CLI 创建的会话。点击“复制链接”分享会话地址。每个参与者使用自己的令牌，链接本身不授予权限。页面只在内存中保留令牌。

内置账号 `developer` 可以在会话中给 `reviewer` 分配旁观、协作或审批权限。第二个浏览器或 CLI 使用 `SAA_REVIEW_TOKEN` 加入。旁观者能读进度，协作者能提交、追加指令和取消任务，审批者能检查参数并决定是否执行。移除成员后不能继续读取。更多成员可通过 `SAA_CONFIG` 配置独立的 user 凭据。用户的 `agentIds` 限定可新建会话的 Agent，空列表表示只能加入已分享的会话。

Web Chat、CLI 与 SDK 共享同一个 Session。页面从快照加载当前状态，随后订阅 SSE，断线后按游标续读。临时预览可能丢失。补充指令在下次推理前生效，有编辑权限的成员可以看到尚未读取的指令。切换设备时保留相同的会话地址即可。跨设备访问应使用可信的 HTTPS 入口保护令牌，服务默认只监听本机。

在上面的模型环境变量基础上，给内置 Agent 显式绑定一个可信项目目录。服务数据目录应放在工作区之外。

```sh
export SAA_APP_HOME="$HOME/.saa-project"
node clients/cli/dist/index.js server --harness pi --workspace /path/to/project
```

| 工具 | 运行条件 |
| --- | --- |
| `read`、`ls`、`find`、`grep` | 启用工作区即可使用。文件读取限 1 MiB，搜索调用系统的 `/usr/bin/grep` |
| `write`、`edit` | 每次执行前在会话中审批。进程在写入后丢失回执时，应先核对文件现状 |
| `bash` | 额外指定 `--allow-shell`，每条命令单独审批。命令以服务账号权限在宿主机运行，可访问工作区之外的资源 |

`SAA_WORKSPACE` 和 `SAA_ALLOW_SHELL=true` 分别对应上述两个选项。TypeScript、Pi 和 Codex 均可使用这些工具。默认配置不开放宿主文件和命令。绑定会固定工作区的规范路径，重启时需保持路径和文件可用。外置 Worker 也需要能访问相同目录。不同租户或不可信项目请使用隔离的 Sandbox 与独立 Hands Worker。自定义 Agent 配置和演示模式保留各自声明的工具集。

Pi 在首次准备推理时保存项目根目录的 `AGENTS.md`、`.pi/prompts/*.md`、`.pi/skills/<名称>/SKILL.md` 与 `.agents/skills/<名称>/SKILL.md`，总计最多 256 KiB。可使用 `/模板名 参数` 和 `/skill:名称 任务`。新建会话会加载更新后的项目指引。不会自动加载本机登录信息、可执行扩展或用户历史。

Codex 使用独立进程。Runtime 在模型步骤提交时保存原生 Thread 的标识和压缩记录，接管时用 `thread/resume` 重开同一线程。一次推理返回的多项工具调用按批次持久化，支持外部工具并行、乱序完成，按原顺序回填。进程内工具逐项执行。检查点覆盖已提交的步骤，推理途中崩溃时会重试未提交的步骤。请在接管实例上使用相同版本的 Codex。

## Worker 部署与 Harness

同一套 `saa.v1` 接口支持三种运行方式。Worker 按租户、模型路由、Harness 和状态版本认领任务。切换 Worker 运行方式可保留原检查点，切换 Harness 需要兼容的状态格式或新建会话。

| `--mode` | 谁启动 Worker | 支持范围 |
| --- | --- | --- |
| `embedded` | App Server 直接加载 Handler，在进程内调用执行接口 | `typescript`、`pi`，默认各 4 个并发槽位 |
| `subprocess` | App Server 启动本机 Worker，退出后按退避策略重启 | `typescript`、`pi`、`codex`、`spring-ai`、`agentscope` |
| `remote` | 运维方独立启动，Worker 主动连接执行接口 | 任何实现 Worker 协议的宿主 |

在解压目录中运行 `node bin/saa.mjs server --harness pi` 可直接加载 Pi Coding Agent SDK。使用 Codex 时，安装支持动态工具的 `codex app-server`，将 `OPENAI_BASE_URL` 和 `SAA_MODEL` 指向支持 Responses API 的服务和模型，然后执行 `node bin/saa.mjs server --harness codex`。可用 `SAA_CODEX_BIN` 指定二进制路径。Java 子进程需要 JDK 和相应 Worker JAR，使用完整发行包。待审批的任务只持有持久记录，不占用推理进程。

设置 `SAA_WORKERS` 可同时启动多个池，第一项是默认 Agent 使用的 Harness。该配置优先于单一模式参数。使用内置配置时，还可以按同名 Agent 进入指定池，例如 `node bin/saa.mjs --agent pi new`。以下三种角色共享同一个 Session API。

```sh
export SAA_WORKERS='[{"harness":"typescript","mode":"embedded","concurrency":4},{"harness":"pi","mode":"subprocess"},{"harness":"spring-ai","mode":"remote"}]'
node bin/saa.mjs server
```

远程池需要另行启动对应 Worker。以独立部署的 Pi 为例，设置 `SAA_URL`、模型环境变量及专用 Worker 令牌后执行下列命令。只将 `SAA_WORKER_TOKEN` 交给 Worker。使用自定义 `SAA_CONFIG` 时，按池通过 `tokenEnv` 指定令牌环境变量名，并在 `agents` 中配置对应的 `harness` 与 `stateVersion`。跨主机访问需配置监听地址和受保护的网络入口。

```sh
SAA_TOKEN="$SAA_WORKER_TOKEN" SAA_HARNESS=pi node bin/agent-worker.mjs
```

## 会话与执行

Durable Session 提供会话、历史消息、快照与事件。Durable Execution 负责调度、模型与工具步骤、等待和恢复。两者默认在同一进程中，按 `SAA_MODE=session` 和 `SAA_MODE=worker` 部署时共享同一个 PostgreSQL 数据库。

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

通过 [Java 和 TypeScript 直接编排](docs/programs.md)，可以把 Activity、并行工具、信号、定时器和模型推理写在同一个处理中。接管时 SDK 复用已完成操作的结果，并校验步骤名称、顺序和输入。多 Agent 应用按 Agent 标识与版本认领任务。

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

Java 客户端对应 `session.submit(requestId, input, 8)` 和 `session.receipt(requestId)`。Managed Agents 用户继续使用平台 SDK。`session.view()` 和 `session.snapshot()` 中的 `executionEngine` 标识执行协议 `saa.v1`。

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

## 连接 Managed Agents

客户端继续使用 Gateway 和平台 SDK。Agent Service 通过签名请求创建独立会话。Runtime 从 `SAA_CONFIG` 指向的 JSON 文件加载 Worker 身份。平台签名密钥、Agent Worker 令牌和 Tool Worker 令牌分别配置。下面的命令从仓库根目录执行，输出每个模型连接的路由摘要。

```sh
node --env-file=managed-agents/deploy/local/.env runtime/tools/model-routes.mjs
```

将示例中的令牌键替换为各自生成的随机值，将路由替换为上面输出的摘要。生产环境使用对应部署的 `MANAGED_DURABLE_MODEL_BINDINGS`。同一租户需要多个模型连接时，按连接分别配置 Worker 和凭据。

```json
{
  "agents": [],
  "tokens": {
    "<agent-worker-token>": {
      "tenant": "default", "kind": "worker", "subject": "agent-pool",
      "harnesses": ["typescript", "pi"], "modelRoutes": ["<model-route>"]
    },
    "<tool-worker-token>": {
      "tenant": "default", "kind": "hands", "subject": "tool-pool",
      "target": "managed-tools"
    }
  }
}
```

- Agent Worker 进程使用 `SAA_URL`、`SAA_TOKEN`、`SAA_MODEL`、`OPENAI_BASE_URL`（含 `/v1`）及 `OPENAI_API_KEY`。按平台冻结的连接配置部署。TypeScript 和 Pi 使用 OpenAI Chat Completions，Codex 使用 Responses API。Spring AI 的本地流式测试模型需设置 `SAA_STREAM=true`。未设置 `modelRoutes` 的 Worker 只认领无模型路由的任务。
- 使用 AgentScope 时，先准备平台所需的 AgentScope Java 快照，在仓库根目录执行 `mvn -B -ntp -f runtime/java/pom.xml -Pagentscope,managed-worker -pl agentscope-worker -am package`。将令牌的 `harnesses` 和平台的 `MANAGED_AGENTS_RUNTIME_HARNESS` 对应设置为 `["agentscope"]` 和 `agentscope`，用 `java -jar runtime/java/agentscope-worker/target/agentscope-worker-0.1.0.jar` 启动。该 Worker 使用非流式模型接口。
- 如需 MCP 或 Sandbox，按[部署指南](../managed-agents/deploy/README.md)启用平台 Tool Worker。它使用专用的 `MANAGED_AGENTS_RUNTIME_HANDS_TOKEN`。记忆和发布文件读取直接由 Agent Service 回调处理。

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

独立 Runtime SDK 直接调用 `session.consume` 与 `session.ack` 确认可靠订阅，控制台及普通客户端用 `watch` 观察任务。更详细的调度、阶段回执、等待与恢复规则见[架构说明](docs/architecture.md)。

## 验证与部署

在源码目录构建后运行 `node --test --test-concurrency=1 tests/deploy/app-server.mjs tests/deploy/workspace.mjs tests/deploy/codex.mjs`。Codex 测试需要本机二进制，可通过 `SAA_CODEX_BIN` 指定。安装 Managed Agents Console 的开发依赖和 Playwright Chromium 后，运行 `node --test tests/deploy/chat.mjs` 验证两个独立浏览器的协作。

Runtime 在接收请求前初始化存储。若 PostgreSQL 仍在启动、入口指向备库或网络暂时不可用，进程按 0.5、1、2、4 秒的间隔最多重试四次。密码或表结构错误会直接导致启动失败。Helm Chart 的启动探针为存储初始化预留 90 秒。

**主备切换时，Session 和 Execution 都要使用同一个 PostgreSQL 写入地址。** 数据库或部署平台负责隔离旧主库、提升备库并切换写入地址。连接到只读备库时，`/healthz` 保持正常，`/readyz` 和依赖数据库的请求返回 `503 UNAVAILABLE`。Runtime 丢弃这条连接，避免用可能滞后的数据判断访问权限和请求是否受理。

切换完成后，客户端用原请求号查询回执。已受理的请求继续观察原 Turn。确认未受理后再以原请求号提交。Runtime 不会自动重放业务事务。若要求切换后保留所有已确认的写入，需配置能提供这一保证的复制和故障切换策略。异步复制发生数据丢失时，需要额外核对工具执行记录。

`tools/acceptance.sh` 运行构建、协议验证、恢复探测和端到端测试，需要 Docker Compose 和 Helm。`tools/release.sh` 生成本地发行包。设置 `MANAGED_AGENTSCOPE_WORKER=true` 可将基于平台快照的 AgentScope Worker 一同打包。发行包内可运行 `node bin/model-routes.mjs` 计算路由，使用 `lib/` 下的 Worker JAR 启动实例。`tools/images.sh` 构建 Runtime 和 Worker 镜像。Compose 和 Helm 配置位于 `deploy/`。协议及适配边界见 [兼容性说明](docs/compatibility.md)。
