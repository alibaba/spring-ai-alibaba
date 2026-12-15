# Spring AI Alibaba

Spring AI Alibaba 支持在 Java 应用中构建智能体，也提供可自部署的智能体托管平台。

- 开发 Agent 或工作流时，可以在 Spring Boot 应用中使用 **Agent Framework** 和 **Graph Core**。相关源码、组件和示例已拆分到下方的独立仓库。
- 需要统一托管 Agent 时，可以部署本仓库的 [Managed Agents](managed-agents/README_zh.md) 平台和 [Personal Agent](docs/managed-clients.md) 客户端，支持版本发布、权限管理、长任务恢复和跨端协作。

## 仓库导航

原来的 Graph、Agent、Admin 等模块已迁移到 [spring-ai-alibaba 组织](https://github.com/spring-ai-alibaba) 下的独立仓库。查找源码、提交 Issue 或参与开发时，可以按原模块名定位。框架的安装与使用见[官方文档](https://java2ai.com/)，历史版本见[发布记录](https://github.com/alibaba/spring-ai-alibaba/releases)。

| 原模块或组件 | 独立仓库 | 用途 |
| --- | --- | --- |
| `spring-ai-alibaba-agent-framework` | [agent-framework](https://github.com/spring-ai-alibaba/agent-framework) | 用 `ReactAgent` 调用工具、管理上下文、编排多 Agent 协作 |
| `spring-ai-alibaba-graph-core` | [graph-core](https://github.com/spring-ai-alibaba/graph-core) | 用 `StateGraph` 定义分支和并行路径，通过检查点恢复工作流 |
| `spring-ai-alibaba-admin` | [spring-ai-alibaba-admin](https://github.com/spring-ai-alibaba/spring-ai-alibaba-admin) | 查看调用链、管理提示词和数据集、运行评测 |
| `spring-ai-alibaba-bom`、`spring-boot-starters/`、`spring-ai-alibaba-sandbox` | [saa-spring-boot-starters](https://github.com/spring-ai-alibaba/saa-spring-boot-starters) | 管理依赖版本，集成 Spring Boot 自动配置和沙箱 |
| `spring-ai-alibaba-studio` | [studio-chat-ui](https://github.com/spring-ai-alibaba/studio-chat-ui) | 为自己的应用嵌入聊天界面，或单独部署前端 |
| Spring AI Extensions | [spring-ai-extensions](https://github.com/spring-ai-alibaba/spring-ai-extensions) | 接入百炼模型、文档读取器、向量库和 MCP |
| 原 `examples/` | [examples](https://github.com/spring-ai-alibaba/examples) | 运行框架示例，学习 Agent、工作流和 RAG 的用法 |
| 官方网站 | [website](https://github.com/spring-ai-alibaba/website) | 查阅或改进框架文档 |

**Agent Framework 基于 Graph Core 构建。** 想先体验对话和工具调用，可以运行 [Chatbot 示例](https://github.com/spring-ai-alibaba/examples/tree/main/framework-examples/chatbot)。需要精确控制每一步的状态和路由时，可以单独使用 Graph Core。两种方式都可以在应用内运行，无需部署 Managed Agents。

## 本仓库的整体架构

团队通过 **Managed Agents** 管理控制台配置模型、工具和权限，发布 Agent 版本。**Personal Agent** 的 Web Chat、CLI 和 ACP 编辑器接入共用平台的会话 API。用户可以在 CLI 发起任务，关闭终端，再从 Web Chat 打开同一会话，查看进度、补充指令或审批工具调用。

```mermaid
flowchart TB
    Clients["Web · CLI · SDK · ACP"] --> GW["Gateway"]
    GW -->|页面与管理 API| CP["Control Plane + Console"]
    GW -->|会话与事件流| AS["Agent Service"]
    CP <-->|版本、权限与会话摘要| MQ["RocketMQ"]
    AS <-->|授权与会话索引| MQ
    AS -->|提交与订阅| RT["Durable Runtime"]
    RT <--> State[("PostgreSQL · 对象存储")]
    Agent["Agent Worker"] -->|认领与提交| RT
    Agent --> Model["模型服务"]
    Worker["Tool Worker"] -->|认领与回执| RT
    Worker --> Tools["Sandbox · MCP"]
    classDef platform fill:#e8f1fa,stroke:#648bad,color:#18364f
    classDef execution fill:#e2f4ef,stroke:#449383,color:#11544d
    class GW,CP platform
    class AS,RT,Agent,Worker execution
```

所有客户端共用 [Gateway](managed-agents/gateway/) 的地址，本地默认为 `http://127.0.0.1:18080`。Gateway 按路径将请求送到两个服务。

| 请求 | 负责组件 | 职责 |
| --- | --- | --- |
| 页面、`/api/**`、`/hooks/**` | [Control Plane](managed-agents/control-plane/) | 托管管理控制台和 Web Chat，管理空间、身份、Agent 版本、模型、工具和授权 |
| `/v1/sessions` 及其子路径 | [Agent Service](managed-agents/agent-service/) | 创建和管理会话，受理和控制任务，通过 SSE 推送事件 |

### 从发布到执行

1. **发布 Agent 并创建会话。** Control Plane 通过 RocketMQ 下发版本和权限变更。Agent Service 提前加载执行配置，在创建会话（Session）时绑定 Agent 版本和资源。发布新版不会改变已有会话的配置，权限变更仍会生效。
2. **提交任务。** 创建会话不会触发推理。用户提交请求后，Agent Service 校验权限，将任务（Turn）提交给独立的 [Durable Runtime](runtime/docs/architecture.md)。Agent Worker 认领任务，运行 Harness 并调用模型。Runtime 保存已提交的进度和结果。Worker 离线时任务可在队列中等待，兼容实例上线后接续原任务。客户端断开后，任务继续执行，重新连接时可以从上次的游标续读事件。
3. **执行远程工具。** 需要沙箱或 MCP 工具时，独立部署的 [Tool Worker](managed-agents/tool-worker/) 从 Runtime 认领工具调用并提交结果。等待期间，Agent Worker 可以释放执行资源。结果到达后，任意兼容 Worker 都可以接手原 Turn。

所有客户端通过 Agent Service 访问会话。任务执行状态以 Runtime 为准。Control Plane 异步接收会话摘要，用于管理查询。只要授权仍有效、所需配置已就绪，控制面短暂不可用时也能继续处理会话。需要临时获取资源的步骤可能要等待控制面恢复。详见[架构与故障边界](managed-agents/docs/durable-reconstruction.md)。

## 项目结构

管理控制台和 Personal Agent Web Chat 共用一个前端，随 Control Plane 一起部署。部署时需连接独立 Runtime，并启动与模型连接、Harness 和状态版本匹配的 Agent Worker。本地部署脚本一并拉起这些组件。

| 目录 | 用途 |
| --- | --- |
| [managed-agents/](managed-agents/README_zh.md) | Gateway、Control Plane、Agent Service、Tool Worker 及其部署配置 |
| [managed-agents/control-plane/console/](managed-agents/control-plane/console/) | 同一个 React 应用，`/` 进入管理控制台，`/personal` 进入个人会话，兼容 `/personal.html` |
| [clients/cli/](clients/cli/)、[clients/acp/](clients/acp/) | Personal Agent 命令行和 ACP 编辑器接入 |
| [sdk/java/](sdk/java/README_zh.md) | Java 应用接入平台 API，包含会话、任务与事件订阅客户端 |
| [sdk/typescript/](sdk/typescript/) | 浏览器和 Node.js 共用的 Managed Agents API 客户端，含本地设备接入 |
| [examples/managed/](examples/managed/) | 使用 Java SDK 接入 Managed Agents 的[会话示例](examples/managed/PersonalChat.java) |
| [conformance/](conformance/)、[tests/e2e/](tests/e2e/) | API 契约、跨端协作和故障恢复验证 |
| [tools/](tools/) | 本机启动、依赖校验、端到端测试和离线打包入口 |
| [runtime/](runtime/README.md) | 独立 Durable Runtime、Harness Adapter 及其专用 SDK、Worker 和示例，单独构建 |

## 本地使用

准备 JDK 21、Maven、Go 1.26、Node.js 22.13+、pnpm 11.22、Docker Compose 和 RocketMQ 5.5.1。首次运行按[平台部署指南](managed-agents/deploy/README.md)配置 AgentScope Java 快照和 RocketMQ 路径。

```sh
make install
tools/managed-native.sh sdk "$HOME/agentscope-3/agentscope-java"
ROCKETMQ_DIST=/absolute/path/rocketmq-all-5.5.1-bin-release tools/managed-native.sh init
make images
make up
tools/managed-native.sh sdk-info
```

访问[控制台](http://127.0.0.1:18080/)和[个人会话](http://127.0.0.1:18080/personal)，或使用 `tools/managed-native.sh cli --help`。登录、设备授权、Skill、MCP、记忆、多人协作和任务交付详见[多端使用指南](docs/managed-clients.md)。应用开发者可以从 [Session API 入门](managed-agents/docs/api-quickstart.md) 开始，或查阅 [API 参考](managed-agents/docs/api-reference.md)。

## 构建与测试

- `make build` 构建 SDK、客户端、统一控制台、平台服务和独立 Runtime。
- `make test` 运行客户端契约、前端测试与 lint、Go 测试和 Java 验证。`make e2e` 面向已启动的本地测试环境，会创建测试账号和任务，部分场景会重启服务。
- `make runtime` 单独安装依赖并构建 Runtime。接入方法、依赖和故障恢复说明见 [Runtime 使用指南](runtime/README.md)。
