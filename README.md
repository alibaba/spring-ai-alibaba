# Agent Runtime

[English](README.en.md) · [3.0 文档](docs/README.md) · [快速体验](#快速体验) · [核心架构](#核心架构) · [RocketMQ 部署](#rocketmq-部署架构) · [源码导航](#目录导航)

**Agent Runtime 是为不同 Agent 开发框架和 Harness 提供持久执行能力的运行时。** 应用只需提交一次请求。用户可以关闭客户端，Agent 可以释放等待中的执行资源，服务升级也可以替换执行实例。回来时，用户看到的仍是同一个任务和它已经完成的工作。

Runtime 把每次受理的请求保存为一个 **Turn**。会话记录回答“用户现在能看到什么”，执行记录回答“接手的实例接下来该做什么”。两者共享持久存储。Harness 继续组织上下文、调用模型并选择工具。

| 我想做什么 | 从哪里开始 |
| --- | --- |
| 在本机体验断点恢复，用 Pi 或 Codex 开发 | [App Server](app-server/README.md) · [快速体验](#快速体验) |
| 为 Spring AI、AgentScope、TypeScript 或其他 Harness 接入持久执行 | [框架接入](harnesses/README.md) · [独立部署](docs/zh/runtime/deployment.md) |
| 发布和托管多个 Agent，管理版本、权限、记忆和工作区 | [Cloud Agents](cloud-agents/README_zh.md) · [平台部署](cloud-agents/deploy/README.md) |
| 将 Agent 接入业务应用，在不同终端协作 | [Agent SDK](sdk/agent/README.md) · [CLI、Web Chat 与 ACP](clients/README.md) |
| 在内网、沙箱或个人设备执行工具 | [工具执行方式](docs/zh/runtime/tools.md) · [Hands Worker](workers/hands/README.md) |

## 快速体验

用两个终端和一个浏览器，验证任务能否跨进程重启继续执行。App Server 内置模拟模型和工具，体验时无需模型密钥。请准备 Node.js 22.19+、pnpm 11.22。

**1. 启动本地 App Server。** 在仓库根目录执行以下命令。默认在一个 Node.js 进程中运行，SQLite 数据保存在 `.agentrt/runtime.db`。

```sh
pnpm install --frozen-lockfile
pnpm run build
export PATH="$PWD/bin:$PATH"
agentrt serve
```

**2. 提交需要审批的任务。** 打开第二个终端，同样在仓库根目录操作。内置的 `review` Agent 会在调用 `build` 工具前等待批准。

```sh
export PATH="$PWD/bin:$PATH"
export AGENTRT_HOME="$PWD/.agentrt/client"
agentrt connect local
sed -n 's/^AGENTRT_TOKEN=//p' .agentrt/local.env | agentrt login
agentrt --agent review new "重启验证"
agentrt --agent review send "build" --request demo-1
agentrt --agent review status
```

**3. 重启后从 Web Chat 接手。** 记下 `send` 返回的 `turnId`。如果任务还在运行，稍后再执行一次 `status`。看到 `[waiting]` 和 `build approval` 后，在第一个终端按 Ctrl+C，重新执行 `agentrt serve`。

打开 [Web Chat](http://127.0.0.1:8100/)，用 `.agentrt/local.env` 中的 `AGENTRT_TOKEN` 登录，选择「重启验证」并点击「批准」。

回到第二个终端，重新运行最后一条 `status` 命令。任务完成后，**同一个 `turnId` 的状态会从 `waiting` 变为 `succeeded`**。在同一会话里原样重跑 `send` 命令，也只会返回原任务的回执。

要使用真实模型、Pi、Codex 或本地文件工具，请按 [App Server 运行指南](runtime/README.md#本地运行) 配置 `server` 命令。

## 核心架构

![会话接口、执行内核与 Worker 的职责和数据流](docs/assets/runtime-zh.svg)

**谁在运行 Agent？** Agent Worker 通过 Adapter 向 Runtime 认领 Turn，在自己的进程内运行 Harness。应用连接会话接口，无需知道 Worker 地址。只有 Runtime 而没有兼容 Worker 时，请求会停在排队状态。

### Runtime 如何保存会话和执行进度

- **[Durable Session](runtime/core/src/session/) 面向用户和应用。** 一个会话（Session）可以包含多个对话分支（Thread），每个分支可以提交多个 Turn。同一分支的请求默认排队，不同分支和会话可以并行。Session 保存消息、请求回执和事件，供各个客户端查询和订阅。
- **[Durable Execution](runtime/core/src/execution/) 面向执行任务的 Worker。** 它管理任务队列、模型步骤、工具调用、等待条件和检查点。Agent Worker 主动认领任务，运行 Harness 的推理循环。实例失联且租约到期后，兼容的 Worker 可以接手，Runtime 会拒绝旧实例迟到的写入。

**Harness Adapter** 在 Agent Worker 内运行。它把不同框架的模型输入、决策和工具调用转换成 Runtime 能记录的步骤。接管时，Adapter 读取检查点，重建 Harness 的原生消息和工具结果，让推理循环从上次提交的位置继续。

Session 和 Execution 共享持久状态。单机 App Server 默认使用 SQLite。部署为共享服务时，会话和执行接口可以分别扩容，连接同一个 PostgreSQL 数据库。详见[组件与部署边界](docs/runtime/architecture.md#组件与部署边界)。

### 从本机到多实例部署

![本机应用、独立服务和 Cloud Agents 的入口与存储](docs/assets/architecture-zh.svg)

App Server 可以把 Runtime、内嵌 Worker 与 Web Chat 放在一起。独立部署时，多个 Runtime 副本共用 PostgreSQL，Worker 可单独扩缩容。Cloud Agents 在同一套执行协议之上增加版本发布、身份授权和资源治理。图中每行代表一个独立环境，跨环境传递上下文需显式导出与导入。

| 运行方式 | 谁提供 Worker | 有工作时怎样唤醒 |
| --- | --- | --- |
| [本地 App Server](app-server/README.md) | App Server 加载内嵌 Worker 或启动本机子进程 | 内嵌使用进程内通知。子进程通过 HTTP 认领 |
| [独立 Runtime](runtime/README.md) | 应用或部署平台启动兼容的 Worker | HTTP 长轮询，任务就绪时提前返回 |
| [Cloud Agents](cloud-agents/README_zh.md) | 平台部署同构 Pi 和独立工具执行器 | Runtime 内置派发，Worker 直连 RocketMQ，再向 Runtime 核验执行权 |

三种路径都遵守同一个 [Worker 协议](docs/zh/runtime/protocol.md)。通知可以重复或延迟，接手前要取得有效租约。详见[任务派发](docs/zh/runtime/dispatch.md)。

### 工具在哪里执行

[普通函数](docs/zh/runtime/tools.md)可以留在 Agent Worker 内。已有远程工具服务时，Runtime 可以通过 Connector 直接提交作业、查询结果。工具需要特定网络、沙箱或设备权限时，可以把执行器（Hands）部署到相应环境。

假设一次远程工具调用需要两小时。Runtime 保存调用标识和等待条件后，Agent Worker 就可以释放资源。工具完成后，Runtime 通过回调或查询取得结果，重新调度原 Turn。接手的 Worker 通过 Adapter 把结果填回对应的工具调用，Harness 再调用模型。**等待期间无需保留原来的 Agent 进程。**

## Runtime 为 Harness 增加了什么

| 使用中遇到的情况 | 接入后的行为 |
| --- | --- |
| 网络超时，不确定请求是否提交成功 | 用同一请求号查询回执，或携带相同输入重试，找回已受理的 Turn |
| 关闭终端，稍后换一台设备继续 | 后台继续执行。新客户端读取快照，再按游标订阅已提交事件。生成中的文字可以实时预览 |
| 模型推理中途进程退出 | 复用已提交的模型决策。如果推理尚未完成，Worker 用保存的输入在重试预算内重新请求模型 |
| 多个工具并行执行，结果先后到达 | 按调用标识分别记录结果，复用已完成的部分，按原调用顺序交回 Harness |
| 工具可能已经执行，回执丢失 | 优先按原执行号查证。只有确认可以安全重试时才重发。结果不明的写操作暂停，等待核实 |
| 等待人工审批、用户输入或定时器 | 保存等待条件，释放执行资源。条件满足后唤醒原 Turn。获授权的用户可在另一端批准、补充指令或取消任务 |
| 一个任务需要多个子 Agent 协作 | 将工作委派到独立的 Thread 并行推进，跟踪父子任务关系，结果返回后继续父任务 |
| 想从之前的决策点尝试另一条路径 | 可以从[已有检查点](runtime/README.md#读取历史与选择恢复位置)创建新分支，保留原来的进度。已经发生的外部操作仍然有效 |
| 应用还有自己的业务进度 | 通过 SDK 显式保存业务状态和具名步骤的结果。接管时恢复业务字段，跳过已经完成的操作 |

**恢复以已提交的状态为准。** 生成中的预览可能丢失，进程内变量需要应用显式保存，工作区文件由存储或 Sandbox 保留。对于有外部副作用的工具，业务服务还需提供幂等键或结果查询接口，才能在回执丢失后安全处理。详见[中断与恢复边界](docs/runtime/compatibility.md#哪些动作可以自动续接)和[可恢复的应用步骤](docs/runtime/programs.md)。

## 接入 Agent 开发框架与 Harness

**根据开发框架或 Harness 选择接入方式。** 自建应用可以固定一种 Harness。应用通过对应的集成包向 Runtime 提交请求，匹配的 Worker 主动认领并执行。开发者无需在业务逻辑中查找 Worker 地址。

| 已有实现 | 开发者接入点 | 持久执行覆盖范围 |
| --- | --- | --- |
| Spring AI | 引入 [`spring-ai-durable-starter`](harnesses/spring-ai-starter/README.md)，指定要接管的 `ChatClient` Bean | 同步或流式提交文本，按请求号找回 Turn，恢复受管模型与工具步骤 |
| AgentScope Java | 引入 [`agentscope-durable-starter`](harnesses/agentscope-starter/README.md) 或 [`agentscope-adapter`](harnesses/agentscope/README.md)，通过 `DurableScopeAgent` 发送用户消息 | 由匹配的 AgentScope Worker 重建已提交的上下文与工具结果 |
| 受管 Pi 或 Codex | `agentrt server --harness pi` 或 `agentrt server --harness codex` | App Server 启动 Worker。Pi 恢复原生消息，Codex 经 `thread/resume` 续接原生 Thread |
| 继续使用自己的 Pi 或 Codex CLI | `agentrt install pi` 或 `agentrt install codex`，指定 `--token-file` | 通过 Pi 扩展或 MCP 将选定任务委派给 Runtime。外层 CLI 保有自己的对话与工具 |

参见[框架与 CLI 接入指南](docs/runtime/agents.md)和[Java 应用示例](examples/runtime/native-java/README.md)。要适配新的框架，可基于 [TypeScript](sdk/adapter/typescript/) 或 [Java](sdk/adapter/java/) Adapter SDK 实现 [`agentrt.v1` 协议](runtime/protocol/openapi.json)，也可用 `defineProgram` 或 `DurableProgram` 显式登记需要恢复的业务步骤。

**选择 Worker 在哪里运行。** App Server 可以在进程内加载 TypeScript 或 Pi（`embedded`），也可以管理本机子进程（`subprocess`），包括 Codex 和 Java Worker。独立部署的 Worker 通过 `remote` 模式接入，可按负载扩容。接管已有任务需要匹配的 Harness、状态格式和模型路由。参见 [Worker 配置](runtime/README.md#worker-部署与-harness)和[适配范围](docs/runtime/compatibility.md)。

## Cloud Agents

[Cloud Agents](cloud-agents/README_zh.md) 是 Runtime 的托管模式，仓库中的实现名为 **Managed Agents**。团队可以在自己的环境里发布 Agent，管理成员权限、模型连接、Skill、MCP、记忆和工作区。用户通过同一个 Gateway 地址访问平台。平台固定使用 **Pi** 执行托管 Agent。发布者选择模型和业务资源，平台可按模型路由部署多个相同类型的 Pi Worker。

![Gateway 分流、签名委托、云端执行与状态存储](docs/assets/cloud-zh.svg)

- **发布与授权。** Control Plane 通过 RocketMQ 下发版本、配置和授权变更。Agent Service 在创建会话时绑定已发布的版本，并异步回传会话摘要。发布新版后，已有会话沿用原版本，权限变更仍然生效。
- **会话与执行。** Gateway 把 `/v1/sessions` 及其子路径直接转给 Agent Service。它校验用户权限，向 Runtime 提交任务并转发事件。只要授权有效、配置齐备，控制面暂时离线时已有会话仍可继续执行。
- **个人与团队协作。** 各个客户端共用平台提供的身份、跨会话记忆和工具。团队成员可在同一会话分工、审批或追踪子任务。满足条件的私有会话还可以分别选择 Pi 推理和文件工具的执行位置。会话历史与任务状态始终由云端保存。

[自部署指南](cloud-agents/deploy/README.md) · [平台 API](cloud-agents/docs/api-reference.md) · [授权与故障边界](cloud-agents/docs/durable-reconstruction.md) · [个人与团队协作](docs/managed-clients.md)

## RocketMQ 部署架构

Cloud Agents 可以按推理和工具负载分别扩容 Pi Worker 和 Hands Worker。**新任务由空闲且匹配的 Pi 实例认领，暂停或取消指令则需要送到正在执行该任务的实例。** Runtime 内置[派发模块](docs/zh/runtime/dispatch.md)，通过 RocketMQ 实现这两种投递方式，无需单独部署 Dispatch 服务。

![Runtime 内置派发，Pi 与 Hands 通过 RocketMQ 收发消息，通过 HTTP 认领任务](docs/assets/dispatch-zh.svg)

| 消息路径 | Topic 后缀 | 路由方式 |
| --- | --- | --- |
| Runtime → Pi | `turn-ready` | 普通 Topic。空闲实例竞争接收通知，携带 `dispatchId` 向 Runtime 认领 Turn |
| Runtime → 当前 Pi 实例 | `turn-owner` | 按实例 ID 订阅 LiteTopic，接收追加指令、暂停或取消信号 |
| Runtime → Hands | `hands-commands`、`hands-controls` | 以 `executionId` 作为 LiteTopic 标识，关联同一次工具执行的命令和取消请求 |
| Hands → Runtime | `hands-updates` | 以同一 `executionId` 回传进度和结果，Runtime 收到完成回执后唤醒原 Turn |

**执行权由 Runtime 管理。** Runtime 和 Pi 通过 Node.js SDK 直连 RocketMQ，Hands 使用 Java SDK。Pi 通过 HTTP 向 Runtime 认领、续租和提交执行状态。Hands 通过 HTTP 认领工具调用，启动前向 Agent Service 核验授权。Hands 将工具回执加密后通过 RocketMQ 回传，超过 1 MiB 的回执通过 HTTP 提交。客户端通过 Gateway 提交请求和订阅 SSE。

**故障后从已提交的状态继续。** Runtime 在同一个 PostgreSQL 事务中保存任务状态和待发记录。Broker 恢复后可以补发通知。若 Pi 实例退出，租约到期后由兼容实例接管。工具回执不明时，先按原执行 ID 查证，避免重复执行有副作用的操作。

[Compose 配置](cloud-agents/deploy/runtime.yaml)已启用 `AGENTRT_DISPATCH=rocketmq`。部署时选择支持 LiteTopic 的 RocketMQ，为同一套 Runtime、Pi 和 Hands 配置相同的 MQ 命名空间。详见[部署指南](cloud-agents/deploy/README.md#云端任务派发)和 [Topic 与消费组配置](cloud-agents/docs/cloud-rocketmq.md)。

## 客户端与 SDK

![客户端通过 Agent SDK 选择本地服务或托管服务](docs/assets/modules-zh.svg)

**各端共享任务进度，各自保存读取位置。** 同一服务上的会话可以从 CLI、浏览器、编辑器和业务应用接续。切换连接只改变后续访问的服务，已有会话、凭据和工作区仍保存在原来的环境。

| 入口 | 本地 App Server | Cloud Agents |
| --- | --- | --- |
| [CLI](clients/cli/) | `agentrt connect local`，默认端口 8100 | `agentrt connect cloud --url https://gateway.example.com` |
| [ACP](clients/acp/) | `agentrt-acp` 读取 CLI 选中的连接 | 同一命令，使用选中的平台账号与空间 |
| [Web Chat](clients/web/) | [本地聊天](http://127.0.0.1:8100/) | [托管聊天](http://127.0.0.1:18080/chat.html)，[个人工作台](http://127.0.0.1:18080/personal) 另提供记忆、设备和团队管理 |
| [TypeScript](sdk/agent/typescript/) | `AgentClient.connect({mode: "local", endpoint, token})` | `mode: "cloud"`，可指定 `tenant` 和 `namespace` |
| [Java](sdk/agent/java/) | `AgentConnection.local(endpoint, () -> token)` | `AgentConnection.cloud(serviceClient)` |

| 你想做什么 | 使用方式 | 对当前会话的影响 |
| --- | --- | --- |
| 从浏览器换到终端 | 在同一服务打开会话，读取快照并续订事件 | 继续观察原任务，保留原权限 |
| 让工具访问自己的电脑，或让本机调用模型 | [配对设备并调整执行位置](docs/managed-clients.md#设备与执行位置) | 会话空闲时切换。模型凭据保存在设备上，获准读取的文件内容可随工具结果写入云端。设备推理会把输入发往所配置的模型服务 |
| 从本地 App Server 转到 Cloud Agents 或另一种 Harness | [导出、检查并确认导入上下文](docs/managed-clients.md#跨服务或框架迁移) | 目标服务创建关联的新会话。原服务继续负责在途任务 |

切换执行位置前可用 `agentrt placement` 检查当前会话。执行 `agentrt placement tool read_file "$DEVICE_ID"` 可预览目标。核对设备、模型服务和工作区，将预览中的 `revision` 和 `digest` 填入原命令的 `--revision N --confirm DIGEST --yes` 参数后提交。若设备配置变化，请[重新预览](docs/managed-clients.md#配对与确认)。

### 选择服务并登录

从源码构建或解压发行包后，在根目录执行 `export PATH="$PWD/bin:$PATH"`，即可使用 `agentrt` 和 `agentrt-acp`。本地演示见[快速体验](#快速体验)。已有平台账号和已发布 Agent 时，按以下方式访问 Gateway。

```sh
agentrt connect cloud --url http://127.0.0.1:18080
# 用自己的凭据文件通过标准输入登录
agentrt login --user "$USER_NAME" < "$PASSWORD_FILE"
agentrt new "团队会话" --agent "$AGENT_ID"
agentrt send "整理当前进度" --request task-001
agentrt watch
```

`connect` 保存模式和地址。CLI 与 ACP 共用客户端目录 `AGENTRT_HOME`，默认为 `~/.agentrt`。App Server 通过 `AGENTRT_APP_HOME` 指定服务数据目录，默认为启动目录下的 `.agentrt`。修改配置后重启编辑器里的 ACP 进程。脚本可设置 `AGENTRT_MODE=local|cloud`、`AGENTRT_URL` 和 `AGENTRT_TOKEN_FILE`。显式设置的地址和凭据会覆盖已保存的值，跨环境切换前请清除这些变量及 `AGENTRT_TOKEN`。浏览器随当前站点选择服务，使用各自的令牌登录。

两种模式都支持 `new`、`open`、`list`、`send`、`status`、`watch`、`steer`、`approve`、`deny` 和 `cancel`。用 `agentrt --help` 查看所选模式的其他命令。运行 `agentrt serve` 始终启动本地演示服务。

### 在应用中接续会话

Web 应用或后端服务使用 `@agentrt/agent-sdk`，Java 应用引入 [`com.alibaba.agentrt:agent-sdk`](sdk/agent/java/README_zh.md)。这两个客户端都能连接本地 App Server 和 Cloud Agents。实现框架适配器或独立工具执行器时，再分别使用 `adapter-sdk` 或 `hands-sdk`。底层 `runtime-sdk` 供直接对接 Runtime 协议的组件使用。

```ts
import { AgentClient } from "@agentrt/agent-sdk";

const client = await AgentClient.connect({ mode, endpoint, token });
const session = client.open(sessionId);
const { turnId } = await session.submit(input, { requestId });
for await (const change of session.watch({ fromSnapshot: true, windowSize: 40, includeMessages: true })) {
  if (change.type === "snapshot") render(change.snapshot);
  if (change.type === "committed") append(change.event);
}
```

SDK 将平台的 Run ID 映射为 `turnId`。如果提交时丢失回执，可以用 `session.receipt(requestId)` 查询。客户端断线后可用 `session.watch({cursor})` 从应用最后处理完成的位置续读。Java 的 `Session.submit(requestId, input)` 同样返回 Turn ID，`findTurn(requestId)` 可查回该 ID，快照和事件保留服务原生字段。

平台扩展通过 `client.cloud` 和 `session.cloud` 访问。详见[会话 API](cloud-agents/docs/api-quickstart.md)、[个人与团队协作](docs/managed-clients.md)及 [Java 平台 API](sdk/agent/java/README_zh.md)。

### 长会话与断线续读

Web Chat 首次打开最近 40 轮，之前未完成的任务和待审批工具仍会出现。CLI 可以用 `agentrt status --window 40` 查看同一范围。应用用 `snapshot.cursor` 接收新事件，用 `snapshot.historyCursor` 向前翻阅历史。两个位置互不影响。

服务端合并同一会话相同进度的并发读取，每个连接独立消费。慢连接可以断开再补读。超过事件保留期时，客户端重新读取快照。参阅[多副本订阅](docs/zh/runtime/subscriptions.md)和[客户端恢复](docs/zh/sdk/events.md)。

## 目录导航

| 目录 | 负责什么 |
| --- | --- |
| [runtime/](runtime/) | `core` 执行与恢复、`protocol` 契约、`storage` 持久化、`server` 服务接口、`connectors` 外部工具对接、`rocketmq` 消息传输 |
| [app-server/](app-server/) | 在本机组装 Runtime、Agent Worker 与 Web Chat，可按配置管理子进程或连接外部 Worker |
| [cloud-agents/](cloud-agents/) | Gateway、Control Plane 与 Console、Agent Service、平台 Tool Worker |
| [clients/](clients/) | CLI、ACP、Web Chat 的唯一源码入口 |
| [sdk/agent/](sdk/agent/) | 业务应用使用 `typescript` 或 `java`。底层 `runtime-ts` 与 `runtime-java` 封装直接访问 Runtime 的协议，供统一 SDK 和需要底层控制的程序使用 |
| [sdk/adapter/](sdk/adapter/) · [sdk/hands/](sdk/hands/) | 开发 Harness 适配器或接入独立工具执行环境 |
| [harnesses/](harnesses/) | TypeScript、Pi、Codex、Spring AI、AgentScope 及委派和工作区适配 |
| [workers/](workers/) | [Agent Worker](workers/agent/README.md) 与 [Hands Worker](workers/hands/README.md)。可选中继独立存放，云端派发内置在 Runtime 中 |
| [examples/](examples/) · [docs/](docs/README.md) · [website/](website/README-zh.md) | 示例、双语使用指南、3.0 文档站与历史版本 |
| [deploy/runtime/](deploy/runtime/README.md) · [tools/](tools/) · [tests/](tests/) · [conformance/](conformance/) | Runtime 部署、构建与发布、集成测试、协议一致性测试。平台部署配置在 [cloud-agents/deploy/](cloud-agents/deploy/) |

[可运行示例](examples/README.md) · [中英文指南](docs/README.md) · [站点源码](website/README-zh.md)

## 构建与验证

所有命令都从仓库根目录执行。开发 Runtime 与客户端时，使用 `pnpm install --frozen-lockfile` 和 `pnpm test`。运行 [Runtime 验证脚本](tools/runtime/acceptance.sh) 还需要 Java、Maven、Docker Compose 和 Helm。

完整平台按[部署指南](cloud-agents/deploy/README.md)准备 AgentScope Java 依赖和 RocketMQ，再执行 `make install`、`make build` 和 `make test`。安装 Console 的 Playwright Chromium、构建平台及 Runtime 镜像并初始化本地环境后，可以分别验证两种连接。

```sh
node --test tests/runtime/deploy/unified.mjs
node clients/web/build.mjs --cloud
AGENTRT_TEST_WEB=true tools/managed-native.sh test-pi
```

两条验证都会从 CLI 提交任务，通过 SDK 查回同一个 Turn，在浏览器检查结果，再由 ACP 加载会话。平台验证在隔离的 Compose 项目中执行，结束后回收该项目的测试资源。


已安装 Docker 时，可单独验证多副本订阅、断线续读和慢连接隔离。将 `AGENTRT_TEST_SUBSCRIBERS` 设为希望同时连接的客户端数。

```sh
AGENTRT_TEST_SUBSCRIBERS=1024 node --test tests/runtime/e2e/subscriptions.test.mjs
```
