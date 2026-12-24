---
title: "选择接入方式与 SDK"
description: "根据开发 Agent、托管 Agent 或调用 Agent 的需求选择 Starter、App Server、平台或客户端 SDK。"
---

# 选择接入方式与 SDK

Runtime 提供会话和执行两类接口。应用通过会话接口提交任务、接收事件。运行 Agent 的 Worker 通过执行接口认领任务、保存进度。先确定你的代码要参与哪一端，再选择 SDK。同一个应用可以同时承担两项职责。

| 我要做的事 | 使用什么 | 谁启动执行实例 |
| --- | --- | --- |
| 用 Spring AI 创建 Agent | [Spring AI Starter](runtime/spring-ai.md) 与原生 `ChatClient` | 业务应用或单独的 Spring Boot 进程 |
| 用 AgentScope Java 编写工具 | [AgentScope Starter](runtime/agentscope.md) 与 `Toolkit` | 业务 JVM |
| 基于 Pi 或 Codex 开发 | [Pi](runtime/pi.md) 或 [Codex](runtime/codex.md) 的 App Server 集成 | 本地由 App Server 启动，独立部署时由部署系统提供 |
| 在原来的助手里发起后台任务 | [Pi 扩展或 Codex MCP](runtime/pi-codex.md) | 目标服务提供 Worker，原助手只委派指定任务 |
| 让团队通过配置发布 Agent | [Cloud Agents](cloud/quick-start.md) | 平台托管统一版本的 Pi |
| 用自己的 UI 调用 Agent | [TypeScript](sdk/typescript.md) 或 [Java 客户端 SDK](sdk/java.md) | 目标服务负责运行，客户端使用会话 API |
| 直接与 Agent 协作 | [CLI、Web Chat 或 ACP](sdk/quick-start.md) | 使用已连接服务的执行实例 |

## 同一个 Java 应用需要两个 SDK 吗？

如果业务入口直接调用受管的 `ChatClient`，Starter 就能提交任务。另一个前端或服务需要独立创建会话、补充指令、接收事件时，再用客户端 SDK。两端通过服务地址、用户身份、会话和请求标识关联，无需交换 Worker 地址。

## 何时需要底层协议？

为尚未支持的框架实现推理恢复时，使用 [Harness Adapter](runtime/adapter.md)。只需把某个工具放进独立网络时，使用 [Hands](runtime/tools.md)。运行基础设施或实现其他语言的 Worker 时，再查看[内核协议](runtime/protocol.md)。
