---
title: "接入 Agent 开发框架与 Harness"
sidebar_label: "接入方式对照"
description: "确定业务代码写在哪里、哪个组件执行 Agent，以及故障恢复覆盖哪些步骤。"
---

# 接入 Agent 开发框架与 Harness

[Runtime](architecture.md) 负责保存任务和调度执行。框架或 Harness 决定如何组织上下文、调用模型和选择工具。接入时，最重要的是确定 **Runtime 能看到哪一步，以及换实例后能从哪一步继续**。

通过 Starter 或 App Server 运行 Agent 时，集成层可以在推理和工具调用之间提交进度。只从原 CLI 委派任务时，Runtime 能接管的是委派出去的任务，外层助手仍管理自己的对话。

| 框架或接入方式 | 在哪里接入 | 进程重启后可以继续什么 |
| --- | --- | --- |
| Spring AI | [`spring-ai-durable-starter`](spring-ai.md) 选择具名 `ChatClient`，绑定模型和工具 Bean | 用请求号找回任务，复用已提交的模型决策与工具结果 |
| AgentScope Java | [`agentscope-durable-starter` 或 `agentscope-adapter`](agentscope.md) 提供 `DurableScopeAgent` | 用原生消息和已确认的并行调用结果重建上下文 |
| Pi Coding Agent | [`agentrt server --harness pi`](pi.md) | 根据消息、工具调用、压缩摘要和固定资源重建 Pi 会话 |
| Codex | [`agentrt server --harness codex`](codex.md) | 通过已保存的原生 Thread 继续，按调用 ID 交还结果 |
| 已在使用的 Pi 或 Codex CLI | [Pi 扩展或 Codex MCP](pi-codex.md) | 查回委派给 Runtime 的任务，外层助手保留自己的对话 |
| 自定义 TypeScript 或 Java 程序 | [`defineProgram` 或 `DurableProgram`](programs.md) | 恢复已提交的具名步骤和显式保存的业务状态 |

## 模型和工具都在我的应用里

以 Spring AI 为例，原应用继续定义 `ChatClient`、`ChatModel` 和业务工具。入口通过 Starter 提交用户消息。Worker 可以随同一个应用启动，主动向 Runtime 认领任务，再用本地模型客户端推进推理。整个过程无需由业务代码查找或调用 Worker 地址。

生产中也可以分开部署。入口只持有提交凭据，执行实例持有 Worker 凭据及模型和工具配置。两边对齐 Agent ID、定义版本和 Runtime 地址。若只有提交端在线，任务会排队。[查看 Java 配置](java-starters.md)

## 我只想改变工具运行的位置

先[注册业务工具](integration-tools.md)，选择执行位置和审批策略。

保留原来的 Harness。进程内工具可以继续用本地方法。需要访问另一网络或 JVM 时，把对应工具交给 [Hands 执行器](tools.md)。已有远程作业服务可以通过 Connector 提交和查询。同一任务中的不同工具可以使用不同的执行方式。

## 平台已经提供 Agent

若要调用已发布的 Agent，使用[客户端 SDK](../sdk/overview.md)即可。若要发布一个基于托管 Pi 的 Agent，在 [Cloud Agents](../cloud/agents.md) 配置模型、指令、工具与工作区。希望继续运行自己的 Spring AI、AgentScope 或 Codex 内核时，选择[自部署 Runtime](deployment.md)。

把工具和状态接入框架后，先在[本地运行](app-server.md)。然后按[生产部署指南](production.md)拆分提交端与执行端，验证换实例后仍能推进同一任务。
