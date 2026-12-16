# Agent Durable Runtime

**让 Agent 在客户端断开、进程重启或长时间等待后，继续完成同一个任务。**

Agent Durable Runtime 是面向任意 Agent 的持久执行内核，为长时间运行的任务提供稳定、可靠的运行环境。你可以继续使用现有的 Harness 来组织上下文、调用模型和选择工具。

Runtime 把每次已受理的请求保存为可查询、可控制的任务（Turn）。它记录任务执行到了哪一步、拿到了哪些结果、还在等什么。原实例退出后，兼容的实例可以接手，用户无需重新提问。

[快速体验](#快速体验) · [核心架构](#核心架构) · [核心能力](#runtime-为-harness-增加了什么) · [接入已有 Agent](#接入已有-agent) · [Cloud Agents](#cloud-agents) · [客户端与 SDK](#客户端与-sdk)

## 从哪里开始

| 你的目标 | 项目模块 | 使用指南 |
| --- | --- | --- |
| 让已有 Agent 支持持久执行 | **[Runtime](runtime/README.md)** 是 TypeScript 实现的内核。App Server 将它与 Worker、Web Chat 组合成单机服务 | [本地运行](#快速体验) · [Harness 适配](docs/runtime/compatibility.md) |
| 为团队托管多个 Agent | **[Cloud Agents](cloud-agents/README_zh.md)** 在 Runtime 之上提供版本发布、资源管理和权限控制 | [平台部署](cloud-agents/deploy/README.md) · [会话 API](cloud-agents/docs/api-quickstart.md) |
| 使用 Agent 或集成到自己的应用 | **客户端与 SDK** 让用户从终端、浏览器、编辑器和业务应用参与同一会话 | [客户端选型](#客户端与-sdk) · [多端协作](docs/managed-clients.md) |

## 快速体验

用两个终端和一个浏览器，验证任务能否跨进程重启继续执行。App Server 内置模拟模型和工具，体验时无需模型密钥。请准备 Node.js 22.19+、pnpm 11.22。

**1. 启动本地 App Server。** 在仓库根目录执行以下命令。默认在一个 Node.js 进程中运行，SQLite 数据保存在 `.saa/runtime.db`。

```sh
pnpm install --frozen-lockfile
pnpm run build
node clients/cli/dist/index.js serve
```

**2. 提交需要审批的任务。** 打开第二个终端，同样在仓库根目录操作。内置的 `review` Agent 会在调用 `build` 工具前等待批准。

```sh
export SAA_HOME="$PWD/.saa/client"
node clients/cli/dist/index.js connect local
sed -n 's/^SAA_TOKEN=//p' .saa/local.env | node clients/cli/dist/index.js login
node clients/cli/dist/index.js --agent review new "重启验证"
node clients/cli/dist/index.js --agent review send "build" --request demo-1
node clients/cli/dist/index.js --agent review status
```

**3. 重启后从 Web Chat 接手。** 记下 `send` 返回的 `turnId`。如果任务还在运行，稍后再执行一次 `status`。看到 `[waiting]` 和 `build approval` 后，在第一个终端按 Ctrl+C，重新执行 `node clients/cli/dist/index.js serve`。

打开 [Web Chat](http://127.0.0.1:8100/)，用 `.saa/local.env` 中的 `SAA_TOKEN` 登录，选择「重启验证」并点击「批准」。

回到第二个终端，重新运行最后一条 `status` 命令。任务完成后，**同一个 `turnId` 的状态会从 `waiting` 变为 `succeeded`**。在同一会话里原样重跑 `send` 命令，也只会返回原任务的回执。

要使用真实模型、Pi、Codex 或本地文件工具，请按 [App Server 运行指南](runtime/README.md#本地运行) 配置 `server` 命令。

## 核心架构

**Harness 决定下一步做什么，Runtime 负责让这一步在中断后能继续。** 自建应用可以直接访问 Runtime。需要团队管理和资源治理时，可以在它上层部署 Cloud Agents。

```mermaid
flowchart TB
    clients["CLI · ACP · Web Chat · 业务应用"] --> sdk["Agent SDK"]
    sdk -->|local| app["App Server"]
    sdk -->|cloud| cloud["Cloud Agents · Gateway"]
    app -->|进程内托管| session
    cloud -->|Agent Service 授权后提交| session
    subgraph runtime["Durable Runtime"]
        session["Durable Session"] -->|提交与控制| execution["Durable Execution"]
    end
    execution <-->|认领与提交| agent["Agent Worker<br/>Harness + Adapter"]
    execution -->|Connector| remote["远程工具服务"]
    execution <-->|认领与回执| hands["Tool Worker（可选）"]
    agent --> model["模型 · 进程内工具"]
    hands --> env["沙箱 · MCP · 设备"]
    classDef core fill:#d9f3ec,stroke:#20816f,color:#124e46
    classDef product fill:#e6effb,stroke:#658db9,color:#183e67
    class session,execution core
    class app,cloud,agent,hands product
```

### Runtime 如何保存会话和执行进度

- **[Durable Session](runtime/core/src/session/) 面向用户和应用。** 一个会话（Session）可以包含多个对话分支（Thread），每个分支可以提交多个 Turn。同一分支的请求默认排队，不同分支和会话可以并行。Session 保存消息、请求回执和事件，供各个客户端查询和订阅。
- **[Durable Execution](runtime/core/src/execution/) 面向执行任务的 Worker。** 它管理任务队列、模型步骤、工具调用、等待条件和检查点。Agent Worker 主动认领任务，运行 Harness 的推理循环。实例失联且租约到期后，兼容的 Worker 可以接手，Runtime 会拒绝旧实例迟到的写入。

**Harness Adapter** 在 Agent Worker 内运行。它把不同框架的模型输入、决策和工具调用转换成 Runtime 能记录的步骤。接管时，Adapter 读取检查点，重建 Harness 的原生消息和工具结果，让推理循环从上次提交的位置继续。

Session 和 Execution 共享持久状态。单机 App Server 默认使用 SQLite。部署为共享服务时，会话和执行接口可以分别扩容，连接同一个 PostgreSQL 数据库。详见[组件与部署边界](docs/runtime/architecture.md#组件与部署边界)。

### 工具在哪里执行

普通函数可以留在 Agent Worker 内。已有远程工具服务时，Runtime 可以通过 Connector 直接提交作业、查询结果。工具需要特定网络、沙箱或设备权限时，可以把执行器（Hands）部署到相应环境。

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

## 接入已有 Agent

任意语言的 Agent 都可以通过 [`saa.v1` 协议](runtime/protocol/openapi.json) 接入。能恢复到哪一步，取决于 Harness 向 Adapter 开放了哪些执行环节。

| 接入方式 | 适合的场景 | 可以接续的范围 |
| --- | --- | --- |
| **委派任务** | 通过 [Pi 扩展或 MCP 工具](harnesses/delegation/) 从已有助手调用 Runtime | 查回、追问或取消委派给 Runtime 的任务。外层助手仍管理自己的对话 |
| **适配 Harness** | 通过 Agent Worker 运行 TypeScript、Pi、Codex、Spring AI 或 AgentScope Java | 保存模型步骤和工具调用，重建原生上下文。Pi 恢复会话消息和工具结果，Codex 通过 `thread/resume` 重开原生 Thread |
| **编写可恢复的处理函数** | 用 [TypeScript](sdk/adapter/typescript/) 或 [Java](sdk/adapter/java/) 把推理、业务操作和等待组合起来 | 通过 `defineProgram` 或 `DurableProgram` 登记步骤，在重放时复用已完成的结果和应用状态 |

**选择 Worker 在哪里运行。** App Server 可以在进程内加载 TypeScript 或 Pi（`embedded`），也可以管理本机子进程（`subprocess`），包括 Codex 和 Java Worker。独立部署的 Worker 通过 `remote` 模式接入，可按负载扩容。接管已有任务需要匹配的 Harness、状态格式和模型路由。参见 [Worker 配置](runtime/README.md#worker-部署与-harness)和[适配范围](docs/runtime/compatibility.md)。

## Cloud Agents

[Cloud Agents](cloud-agents/README_zh.md) 是 Runtime 的托管模式，仓库中的实现名为 **Managed Agents**。团队可以在自己的环境里发布 Agent，管理成员权限、模型连接、Skill、MCP、记忆和工作区。用户通过同一个 Gateway 地址访问平台。

```mermaid
flowchart LR
    gw["Gateway"] -->|页面 · 管理 API| cp["Control Plane + Console"]
    gw -->|会话 · SSE| service["Agent Service"]
    cp <-->|RocketMQ| service
    service -->|签名委托| rt["Durable Runtime"]
    classDef core fill:#d9f3ec,stroke:#20816f,color:#124e46
    class rt core
```

- **发布与授权。** Control Plane 通过 RocketMQ 下发版本、配置和授权变更。Agent Service 在创建会话时绑定已发布的版本，并异步回传会话摘要。发布新版后，已有会话沿用原版本，权限变更仍然生效。
- **会话与执行。** Gateway 把 `/v1/sessions` 及其子路径直接转给 Agent Service。它校验用户权限，向 Runtime 提交任务并转发事件。只要授权有效、配置齐备，控制面暂时离线时已有会话仍可继续执行。
- **个人与团队协作。** Personal Agent 使用平台提供的身份、跨会话记忆和工具。团队成员可在同一会话分工、审批或追踪子任务。个人可以让云端 Agent 继续推理，只把读取指定文件的操作交给已配对的本地设备。

[自部署指南](cloud-agents/deploy/README.md) · [平台 API](cloud-agents/docs/api-reference.md) · [授权与故障边界](cloud-agents/docs/durable-reconstruction.md) · [个人与团队协作](docs/managed-clients.md)

## 客户端与 SDK

**一套客户端，两种连接方式。** 同一服务上的会话可以从 CLI、浏览器、编辑器和业务应用接续。切换连接只改变后续访问的服务，已有会话、凭据和工作区仍保存在原来的环境。

| 入口 | 本地 App Server | Cloud Agents |
| --- | --- | --- |
| [CLI](clients/cli/) | `saa connect local`，默认端口 8100 | `saa connect cloud --url https://gateway.example.com` |
| [ACP](clients/acp/) | `saa-acp` 读取 CLI 选中的连接 | 同一命令，使用选中的平台账号与空间 |
| [Web Chat](clients/web/) | [本地聊天](http://127.0.0.1:8100/) | [托管聊天](http://127.0.0.1:18080/chat.html)，[个人工作台](http://127.0.0.1:18080/personal) 另提供记忆、设备和团队管理 |
| [TypeScript](sdk/agent/typescript/) | `AgentClient.connect({mode: "local", endpoint, token})` | `mode: "cloud"`，可指定 `tenant` 和 `namespace` |
| [Java](sdk/agent/java/) | `AgentConnection.local(endpoint, () -> token)` | `AgentConnection.cloud(serviceClient)` |

### 选择服务并登录

从源码运行时，将 `saa` 和 `saa-acp` 分别替换为 `node clients/cli/dist/index.js` 和 `node clients/acp/dist/index.js`。本地演示见[快速体验](#快速体验)。已有平台账号和已发布 Agent 时，按以下方式访问 Gateway。

```sh
saa connect cloud --url http://127.0.0.1:18080
# 用自己的凭据文件通过标准输入登录
saa login --user "$USER_NAME" < "$PASSWORD_FILE"
saa new "团队会话" --agent "$AGENT_ID"
saa send "整理当前进度" --request task-001
saa watch
```

`connect` 保存模式和地址，CLI 与 ACP 在相同的 `SAA_HOME` 下共享配置。修改配置后重启编辑器里的 ACP 进程。脚本可设置 `SAA_MODE=local|cloud`、`SAA_URL` 和 `SAA_TOKEN_FILE`。显式设置的地址和凭据会覆盖已保存的值，跨环境切换前请清除这些变量及 `SAA_TOKEN`。浏览器随当前站点选择服务，使用各自的令牌登录。

两种模式都支持 `new`、`open`、`list`、`send`、`status`、`watch`、`steer`、`approve`、`deny` 和 `cancel`。用 `saa --help` 查看所选模式的其他命令。运行 `saa serve` 始终启动本地演示服务。

### 在应用中接续会话

```ts
import { AgentClient } from "@saa/agent-sdk";

const client = await AgentClient.connect({ mode, endpoint, token });
const session = client.open(sessionId);
const { turnId } = await session.submit(input, { requestId });
for await (const change of session.watch({ fromSnapshot: true })) {
  if (change.type === "snapshot") render(change.snapshot);
  if (change.type === "committed") append(change.event);
}
```

SDK 将平台的 Run ID 映射为 `turnId`。如果提交时丢失回执，可以用 `session.receipt(requestId)` 查询。客户端断线后可用 `session.watch({cursor})` 从上一次提交的游标续读。Java 的 `Session.submit(requestId, input)` 同样返回 Turn ID，`findTurn(requestId)` 可查回该 ID，快照和事件保留服务原生字段。

平台扩展通过 `client.cloud` 和 `session.cloud` 访问。详见[会话 API](cloud-agents/docs/api-quickstart.md)、[个人与团队协作](docs/managed-clients.md)及 [Java 平台 API](sdk/agent/java/README_zh.md)。

## 目录导航

| 目录 | 负责什么 |
| --- | --- |
| [runtime/](runtime/) | `core` 执行与恢复、`protocol` 契约、`storage` 持久化、`server` 服务接口、`connectors` 外部工具对接 |
| [app-server/](app-server/) | 在本机组装 Runtime、Agent Worker 与 Web Chat，可按配置管理子进程或连接外部 Worker |
| [cloud-agents/](cloud-agents/) | Gateway、Control Plane 与 Console、Agent Service、平台 Tool Worker |
| [clients/](clients/) | CLI、ACP、Web Chat 的唯一源码入口 |
| [sdk/agent/](sdk/agent/) | 业务应用使用 `typescript` 或 `java`。底层 `runtime-ts` 与 `runtime-java` 封装直接访问 Runtime 的协议，供统一 SDK 和需要底层控制的程序使用 |
| [sdk/adapter/](sdk/adapter/) · [sdk/hands/](sdk/hands/) | 开发 Harness 适配器或接入独立工具执行环境 |
| [harnesses/](harnesses/) | TypeScript、Pi、Codex、Spring AI、AgentScope 及委派和工作区适配 |
| [workers/](workers/) | Agent 任务认领与推理、Hands 工具执行、RocketMQ 中继 |
| [examples/](examples/) · [docs/](docs/) | 示例和使用指南 |
| [deploy/](deploy/) · [tools/](tools/) · [tests/](tests/) · [conformance/](conformance/) | Runtime 部署、构建与发布、集成测试、协议一致性测试。平台部署配置在 [cloud-agents/deploy/](cloud-agents/deploy/) |

## 构建与验证

所有命令都从仓库根目录执行。开发 Runtime 与客户端时，使用 `pnpm install --frozen-lockfile` 和 `pnpm test`。运行 [Runtime 验证脚本](tools/runtime/acceptance.sh) 还需要 Java、Maven、Docker Compose 和 Helm。

完整平台按[部署指南](cloud-agents/deploy/README.md)准备 AgentScope Java 依赖和 RocketMQ，再执行 `make install`、`make build` 和 `make test`。安装 Console 的 Playwright Chromium、构建平台及 Runtime 镜像并初始化本地环境后，可以分别验证两种连接。

```sh
node --test tests/runtime/deploy/unified.mjs
SAA_TEST_WEB=true node tests/runtime/managed-gateway.mjs
```

两条验证都会从 CLI 提交任务，通过 SDK 查回同一个 Turn，在浏览器检查结果，再由 ACP 加载会话。平台验证在隔离的 Compose 项目中执行，结束后回收该项目的测试资源。
