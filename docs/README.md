# Agent Runtime 3.0

[中文快速开始](zh/quick-start.md) · [Quickstart](en/quick-start.md) · [源码与构建](../README.md)

![Agent Runtime 部署方式](assets/architecture-zh.svg)

| 你想做什么 | 中文 | English |
| --- | --- | --- |
| 接入框架或运行自己的 Agent | [核心架构](zh/runtime/architecture.md) · [选择集成](zh/runtime/harnesses.md) | [Architecture](en/runtime/architecture.md) · [Integrations](en/runtime/harnesses.md) |
| 发布和托管 Agent | [平台架构](zh/cloud/overview.md) · [自部署](zh/cloud/deployment.md) | [Cloud Agents](en/cloud/overview.md) · [Deployment](en/cloud/deployment.md) |
| 开发会话客户端 | [SDK 与客户端](zh/sdk/overview.md) · [断线续读](zh/sdk/events.md) | [Clients](en/sdk/overview.md) · [Resuming a stream](en/sdk/events.md) |

[组件源码导航](../README.md#目录导航) · [English architecture map](assets/architecture-en.svg)

## Runtime

| 中文 | English |
| --- | --- |
| [Agent Runtime 概览](zh/overview.md) | [Agent Runtime overview](en/overview.md) |
| [为什么需要持久执行](zh/why.md) | [Why durable execution matters](en/why.md) |
| [快速开始](zh/quick-start.md) | [Quickstart](en/quick-start.md) |
| [核心概念](zh/concepts.md) | [Core concepts](en/concepts.md) |
| [选择接入方式与 SDK](zh/choose.md) | [Choose an integration and SDK](en/choose.md) |
| [Durable Runtime 核心架构](zh/runtime/architecture.md) | [Durable Runtime architecture](en/runtime/architecture.md) |
| [会话与任务](zh/runtime/sessions.md) | [Sessions and Turns](en/runtime/sessions.md) |
| [会话事件与持久化边界](zh/runtime/event-log.md) | [Session events and persistence](en/runtime/event-log.md) |
| [多副本订阅与长会话恢复](zh/runtime/subscriptions.md) | [Subscriptions across replicas and long sessions](en/runtime/subscriptions.md) |
| [调度、等待与故障接管](zh/runtime/scheduling.md) | [Scheduling, waits and worker takeover](en/runtime/scheduling.md) |
| [任务派发与 Worker 认领](zh/runtime/dispatch.md) | [Task dispatch and Worker claims](en/runtime/dispatch.md) |
| [中断与恢复](zh/runtime/recovery.md) | [Interruption and recovery](en/runtime/recovery.md) |
| [接入 Agent 开发框架与 Harness](zh/runtime/harnesses.md) | [Integrate agent frameworks and harnesses](en/runtime/harnesses.md) |
| [接入 Spring AI](zh/runtime/spring-ai.md) | [Spring AI integration](en/runtime/spring-ai.md) |
| [接入 AgentScope Java](zh/runtime/agentscope.md) | [AgentScope Java integration](en/runtime/agentscope.md) |
| [Java 环境与恢复验证](zh/runtime/java-starters.md) | [Java setup and recovery test](en/runtime/java-starters.md) |
| [接入 Pi](zh/runtime/pi.md) | [Pi integration](en/runtime/pi.md) |
| [接入 Codex](zh/runtime/codex.md) | [Codex integration](en/runtime/codex.md) |
| [受管运行与 CLI 委派](zh/runtime/pi-codex.md) | [Managed execution and CLI delegation](en/runtime/pi-codex.md) |
| [在应用中接入业务工具](zh/runtime/integration-tools.md) | [Integrate business tools](en/runtime/integration-tools.md) |
| [工具与执行环境](zh/runtime/tools.md) | [Tools and execution environments](en/runtime/tools.md) |
| [可恢复程序与业务状态](zh/runtime/programs.md) | [Durable programs and application state](en/runtime/programs.md) |
| [本地 App Server](zh/runtime/app-server.md) | [Local App Server](en/runtime/app-server.md) |
| [从本地开发到生产部署](zh/runtime/production.md) | [From local development to production](en/runtime/production.md) |
| [部署独立 Runtime](zh/runtime/deployment.md) | [Deploy a shared runtime](en/runtime/deployment.md) |
| [诊断未完成的任务](zh/runtime/troubleshooting.md) | [Troubleshoot a stalled task](en/runtime/troubleshooting.md) |
| [开发 Harness Adapter](zh/runtime/adapter.md) | [Build a harness adapter](en/runtime/adapter.md) |
| [Runtime API 与 Worker 协议](zh/runtime/protocol.md) | [Runtime API and worker protocols](en/runtime/protocol.md) |

## Cloud Agents

| 中文 | English |
| --- | --- |
| [Cloud Agents 概览](zh/cloud/overview.md) | [Cloud Agents overview](en/cloud/overview.md) |
| [创建第一个托管会话](zh/cloud/quick-start.md) | [Your first hosted session](en/cloud/quick-start.md) |
| [Agent 定义与版本](zh/cloud/agents.md) | [Agent definitions and versions](en/cloud/agents.md) |
| [工作区、Skill 与 MCP](zh/cloud/workspace.md) | [Workspaces, skills and MCP](en/cloud/workspace.md) |
| [跨会话记忆](zh/cloud/memory.md) | [Cross-session memory](en/cloud/memory.md) |
| [模型、工具与执行环境](zh/cloud/tools.md) | [Models, tools and execution environments](en/cloud/tools.md) |
| [托管会话与执行授权](zh/cloud/sessions.md) | [Hosted sessions and execution grants](en/cloud/sessions.md) |
| [共享会话与团队权限](zh/cloud/collaboration.md) | [Shared sessions and team permissions](en/cloud/collaboration.md) |
| [子任务、触发器与待办](zh/cloud/tasks.md) | [Subtasks, triggers and inbox](en/cloud/tasks.md) |
| [渠道接入与结果投递](zh/cloud/channels.md) | [Channels and result delivery](en/cloud/channels.md) |
| [会话 HTTP API](zh/cloud/api.md) | [Session HTTP API](en/cloud/api.md) |
| [自部署与运行维护](zh/cloud/deployment.md) | [Self-hosting and operations](en/cloud/deployment.md) |
| [验证托管执行与升级](zh/cloud/operations.md) | [Verify and upgrade hosted execution](en/cloud/operations.md) |

## 多端协作 · Clients & Collaboration

| 中文 | English |
| --- | --- |
| [多端接入与协作](zh/sdk/overview.md) | [Clients & Collaboration](en/sdk/overview.md) |
| [从另一个客户端接手任务](zh/sdk/quick-start.md) | [Continue a task from another client](en/sdk/quick-start.md) |
| [Agent Runtime CLI](zh/sdk/cli.md) | [Agent Runtime CLI](en/sdk/cli.md) |
| [Web Chat 多端协作](zh/sdk/web-chat.md) | [Web Chat across devices](en/sdk/web-chat.md) |
| [编辑器接入 ACP](zh/sdk/acp.md) | [Editor integration with ACP](en/sdk/acp.md) |
| [订阅事件与断线续读](zh/sdk/events.md) | [Streaming and reconnecting](en/sdk/events.md) |
| [邀请成员与协同审批](zh/sdk/collaboration.md) | [Invite collaborators and review actions](en/sdk/collaboration.md) |
| [跨会话待办与通知](zh/sdk/inbox.md) | [Inbox and notifications](en/sdk/inbox.md) |
| [个人设备与执行位置](zh/cloud/devices.md) | [Personal devices and execution placement](en/cloud/devices.md) |
| [跨端接续与上下文迁移](zh/sdk/personal.md) | [Resume across clients and transfer context](en/sdk/personal.md) |
| [TypeScript SDK](zh/sdk/typescript.md) | [TypeScript SDK](en/sdk/typescript.md) |
| [Java SDK](zh/sdk/java.md) | [Java SDK](en/sdk/java.md) |
| [会话 API 对照](zh/sdk/reference.md) | [Session API reference](en/sdk/reference.md) |

## 补充指南 · Additional guides

[核心架构](runtime/architecture.md) · [框架与 CLI 接入](runtime/agents.md) · [恢复边界](runtime/compatibility.md) · [可恢复的应用步骤](runtime/programs.md) · [客户端与多端协作](managed-clients.md)
