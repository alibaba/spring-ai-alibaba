# Agent Durable Runtime

**让 Agent 在客户端断开、进程重启或长时间等待后，继续完成同一个任务。**

Agent Durable Runtime 是面向任意 Agent 的持久执行内核，为长时间运行的任务提供稳定、可靠的运行环境。你可以继续使用现有的 Harness 来组织上下文、调用模型和选择工具。

Runtime 把每次已受理的请求保存为可查询、可控制的任务（Turn）。它记录任务执行到了哪一步、拿到了哪些结果、还在等什么。原实例退出后，兼容的实例可以接手，用户无需重新提问。

[快速体验](#快速体验) · [核心架构](#核心架构) · [核心能力](#runtime-为-harness-增加了什么) · [接入已有 Agent](#接入已有-agent) · [Cloud Agents](#cloud-agents) · [客户端与 SDK](#客户端与-sdk)

## 从哪里开始

| 你的目标 | 项目模块 | 使用指南 |
| --- | --- | --- |
| 让已有 Agent 支持持久执行 | **[Runtime](runtime/README.md)** 是 TypeScript 实现的内核。App Server 将它与 Worker、Web Chat 组合成单机服务 | [本地运行](#快速体验) · [Harness 适配](runtime/docs/compatibility.md) |
| 为团队托管多个 Agent | **[Cloud Agents](managed-agents/README_zh.md)** 在 Runtime 之上提供版本发布、资源管理和权限控制 | [平台部署](managed-agents/deploy/README.md) · [会话 API](managed-agents/docs/api-quickstart.md) |
| 使用 Agent 或集成到自己的应用 | **客户端与 SDK** 让用户从终端、浏览器、编辑器和业务应用参与同一会话 | [客户端选型](#客户端与-sdk) · [多端协作](docs/managed-clients.md) |

## 快速体验

用两个终端和一个浏览器，验证任务能否跨进程重启继续执行。App Server 内置模拟模型和工具，体验时无需模型密钥。请准备 Node.js 22.19+、pnpm 11.22 和 Make。

**1. 启动本地 App Server。** 在仓库根目录执行以下命令。默认在一个 Node.js 进程中运行，SQLite 数据保存在 `runtime/.saa/runtime.db`。

```sh
cd runtime
make install
make ts
node clients/cli/dist/index.js serve
```

**2. 提交需要审批的任务。** 打开第二个终端，从仓库根目录进入同一个 `runtime/`。内置的 `review` Agent 会在调用 `build` 工具前等待批准。

```sh
cd runtime
export SAA_TOKEN="$(sed -n 's/^SAA_TOKEN=//p' .saa/local.env)"
export SAA_HOME="$PWD/.saa/client"
node clients/cli/dist/index.js --agent review new "重启验证"
node clients/cli/dist/index.js --agent review send "build" --request demo-1
node clients/cli/dist/index.js --agent review status
```

**3. 重启后从 Web Chat 接手。** 记下 `send` 返回的 `turnId`。如果任务还在运行，稍后再执行一次 `status`。看到 `[waiting]` 和 `build approval` 后，在第一个终端按 Ctrl+C，重新执行 `node clients/cli/dist/index.js serve`。

打开 [Web Chat](http://127.0.0.1:8100/)，用 `runtime/.saa/local.env` 中的 `SAA_TOKEN` 登录，选择「重启验证」并点击「批准」。

回到第二个终端，重新运行最后一条 `status` 命令。任务完成后，**同一个 `turnId` 的状态会从 `waiting` 变为 `succeeded`**。在同一会话里原样重跑 `send` 命令，也只会返回原任务的回执。

要使用真实模型、Pi、Codex 或本地文件工具，请按 [App Server 运行指南](runtime/README.md#本地运行) 配置 `server` 命令。

## 核心架构

**Harness 决定下一步做什么，Runtime 负责让这一步在中断后能继续。** 自建应用可以直接访问 Runtime。需要团队管理和资源治理时，可以在它上层部署 Cloud Agents。

```mermaid
flowchart TB
    direct["本地客户端 · 自建应用"] -->|直连| session
    cloud["Cloud Agents"] -->|授权后提交| session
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
    class cloud,agent,hands product
```

### Runtime 如何保存会话和执行进度

- **[Durable Session](runtime/core/src/session/) 面向用户和应用。** 一个会话（Session）可以包含多个对话分支（Thread），每个分支可以提交多个 Turn。同一分支的请求默认排队，不同分支和会话可以并行。Session 保存消息、请求回执和事件，供各个客户端查询和订阅。
- **[Durable Execution](runtime/core/src/execution/) 面向执行任务的 Worker。** 它管理任务队列、模型步骤、工具调用、等待条件和检查点。Agent Worker 主动认领任务，运行 Harness 的推理循环。实例失联且租约到期后，兼容的 Worker 可以接手，Runtime 会拒绝旧实例迟到的写入。

**Harness Adapter** 在 Agent Worker 内运行。它把不同框架的模型输入、决策和工具调用转换成 Runtime 能记录的步骤。接管时，Adapter 读取检查点，重建 Harness 的原生消息和工具结果，让推理循环从上次提交的位置继续。

Session 和 Execution 共享持久状态。单机 App Server 默认使用 SQLite。部署为共享服务时，会话和执行接口可以分别扩容，连接同一个 PostgreSQL 数据库。详见[组件与部署边界](runtime/docs/architecture.md#组件与部署边界)。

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

**恢复以已提交的状态为准。** 生成中的预览可能丢失，进程内变量需要应用显式保存，工作区文件由存储或 Sandbox 保留。对于有外部副作用的工具，业务服务还需提供幂等键或结果查询接口，才能在回执丢失后安全处理。详见[中断与恢复边界](runtime/docs/compatibility.md#哪些动作可以自动续接)和[可恢复的应用步骤](runtime/docs/programs.md)。

## 接入已有 Agent

任意语言的 Agent 都可以通过 [`saa.v1` 协议](runtime/protocol/openapi.json) 接入。能恢复到哪一步，取决于 Harness 向 Adapter 开放了哪些执行环节。

| 接入方式 | 适合的场景 | 可以接续的范围 |
| --- | --- | --- |
| **委派任务** | 通过 [Pi 扩展或 MCP 工具](runtime/adapters/harness-tools/) 从已有助手调用 Runtime | 查回、追问或取消委派给 Runtime 的任务。外层助手仍管理自己的对话 |
| **适配 Harness** | 通过 Agent Worker 运行 TypeScript、Pi、Codex、Spring AI 或 AgentScope Java | 保存模型步骤和工具调用，重建原生上下文。Pi 恢复会话消息和工具结果，Codex 通过 `thread/resume` 重开原生 Thread |
| **编写可恢复的处理函数** | 用 [TypeScript](runtime/sdk/adapter-ts/) 或 [Java](runtime/java/adapter-sdk/) 把推理、业务操作和等待组合起来 | 通过 `defineProgram` 或 `DurableProgram` 登记步骤，在重放时复用已完成的结果和应用状态 |

**选择 Worker 在哪里运行。** App Server 可以在进程内加载 TypeScript 或 Pi（`embedded`），也可以管理本机子进程（`subprocess`），包括 Codex 和 Java Worker。独立部署的 Worker 通过 `remote` 模式接入，可按负载扩容。接管已有任务需要匹配的 Harness、状态格式和模型路由。参见 [Worker 配置](runtime/README.md#worker-部署与-harness)和[适配范围](runtime/docs/compatibility.md)。

## Cloud Agents

[Cloud Agents](managed-agents/README_zh.md) 是 Runtime 的托管模式，仓库中的实现名为 **Managed Agents**。团队可以在自己的环境里发布 Agent，管理成员权限、模型连接、Skill、MCP、记忆和工作区。用户通过同一个 Gateway 地址访问平台。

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

[自部署指南](managed-agents/deploy/README.md) · [平台 API](managed-agents/docs/api-reference.md) · [授权与故障边界](managed-agents/docs/durable-reconstruction.md) · [个人与团队协作](docs/managed-clients.md)

## 客户端与 SDK

在终端发起任务，在浏览器跟进或审批，在编辑器中继续对话，也可以把 Agent 嵌入自己的产品。连接同一服务、拥有相应权限的客户端可以接续同一会话。**先选服务端，再选对应的客户端和凭据。**

| 入口 | 直连 Runtime / App Server | 通过 Cloud Agents |
| --- | --- | --- |
| 本地默认地址 | [App Server · 8100](http://127.0.0.1:8100/) | [Gateway · 18080](http://127.0.0.1:18080/) |
| Web Chat | [App Server 内置页面](runtime/app-server/) | [管理控制台与个人会话](managed-agents/control-plane/console/)，个人入口为 `/personal` |
| CLI | [`saa-runtime`](runtime/clients/cli/) | [`saa`](clients/cli/) |
| 编辑器接入（ACP） | [`saa-runtime-acp`](runtime/clients/acp/) | [`saa-acp`](clients/acp/) |
| TypeScript SDK | [`@saa/runtime-sdk`](runtime/sdk/typescript/) · [示例](runtime/examples/client.mjs) | [`@saa/agent-sdk`](sdk/typescript/) · [示例](docs/managed-clients.md#agent-sdk) |
| Java SDK | [Runtime SDK](runtime/java/agent-sdk/) · [示例](runtime/examples/Chat.java) | [平台 SDK](sdk/java/README_zh.md) · [示例](examples/managed/PersonalChat.java) |

例如，直连 Runtime 的 TypeScript 应用可以查回快速体验中由 CLI 提交、在浏览器批准的任务。用 `SAA_TOKEN` 作为 `token`，将 `sessionId` 设为 `send` 返回的会话 ID。

```ts
import { AgentClient } from "@saa/runtime-sdk";

const client = new AgentClient("http://127.0.0.1:8100", token);
const session = client.open(sessionId);
const receipt = await session.receipt("demo-1");

if (receipt.found) {
  const turn = await session.turn(receipt.result.turnId);
  console.log(turn.turnId, turn.status, turn.output);
}
```

接入 Cloud Agents 时，可以从[创建会话和订阅事件](managed-agents/docs/api-quickstart.md)开始。构建个人助手时，参见[跨会话记忆](docs/managed-clients.md#个人身份与跨会话记忆)和[设备接入](docs/managed-clients.md#个人设备-hands)。构建团队应用时，参见[共享会话与多渠道协作](docs/managed-clients.md#共享会话与多渠道协作)和[任务中心](docs/managed-clients.md#super-agent-与任务中心)。

## 构建与验证

只开发 Runtime 时，进入 `runtime/` 执行 `make install`、`make ts` 和 `pnpm test`。完整验证使用 [`tools/acceptance.sh`](runtime/tools/acceptance.sh)，还需 Java、Maven、Docker Compose 和 Helm。部署配置见 [Compose 与 Helm](runtime/deploy/)。

构建完整平台时，先按[部署指南](managed-agents/deploy/README.md)准备 AgentScope Java 依赖和 RocketMQ。在仓库根目录执行 `make install`、`make build` 和 `make test`。`make e2e` 需要已启动的独立测试环境，会创建测试账号和任务，部分场景会重启服务。
