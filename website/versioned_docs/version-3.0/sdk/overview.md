---
title: "多端接入与协作"
description: "通过 CLI、Web Chat、ACP 和 Agent SDK 连接本地或云端会话，跨端跟踪进度、协作并选择执行位置。"
---

# 多端接入与协作

**在 CLI 发起任务，关掉终端后，仍能在浏览器中查看进度、批准工具调用，再从编辑器补充指令。** [Durable Session](../runtime/sessions.md) 保存会话和事件，[Durable Execution](../runtime/scheduling.md) 负责在后台推进原任务。每个客户端只需连接原服务、打开同一会话，就能读回自己有权查看的进展。

使用 [Cloud Agents](../cloud/overview.md) 时，还可以邀请其他人加入会话。成员用自己的身份登录，按角色查看进度、补充信息或处理审批。

[快速开始](quick-start.md) · [邀请成员](collaboration.md) · [跨会话待办](inbox.md) · [客户端 SDK 对照](reference.md)

![应用、CLI、Web Chat 与编辑器通过 Agent SDK 接入本地 App Server 或 Cloud Agents](/img/docs-3.0/modules-zh.svg)

应用从[会话 SDK](reference.md)进入，服务端开发者可按需接入[框架](../runtime/harnesses.md)或[工具执行器](../runtime/tools.md)。客户端只需目标服务的地址和用户凭据。

## 先选择会话保存在哪里

| 比较项 | 本地 App Server | Cloud Agents |
| --- | --- | --- |
| 适合 | 在个人电脑上开发，自己选择 Pi、Codex 或其他已接入的 Harness | 让云端持续执行，使用托管资源、个人记忆和团队权限 |
| 默认地址 | `http://127.0.0.1:8100` | 自部署 Gateway `http://127.0.0.1:18080` |
| 如何开始 | [启动并登录 App Server](../quick-start.md) | [登录平台并初始化个人 Agent](../cloud/quick-start.md) |
| 关机后 | 服务停止，保留原数据目录，重启后可恢复 | 云端工作继续。分给本机的步骤等待设备重新上线 |

每个服务独立保存会话和权限。切换客户端时，用自己的凭据打开原会话。协作者需要[对应角色](../cloud/collaboration.md)。只有打算开启新对话时才调用 `createSession`。

## 再选一个入口

| 我想做什么 | 使用方式 |
| --- | --- |
| 发起、查回或取消请求 | [CLI](cli.md) · 用请求号找回原任务 |
| 打开历史、检查工具参数、审批 | [Web Chat](web-chat.md) · 在浏览器登录同一服务 |
| 从编辑器加入工作 | [ACP](acp.md) · 用 `session/load` 打开会话 |
| 把会话接进业务应用 | [TypeScript SDK](typescript.md) 或 [Java SDK](java.md) · 提交请求并[订阅事件](events.md) |

这里的 **Agent SDK** 是会话客户端。要开发自己的推理逻辑或注册业务方法，先看 [Agent Runtime 的框架集成](../runtime/harnesses.md)。

## 换终端、换执行位置，还是换服务？

- **只换终端**。在同一服务打开原会话，读取快照后接收新事件。任务 ID 和已有审批都不变。
- **让云端 Agent 用我的电脑**。配对设备后，在空闲的个人会话中分别选择[模型步骤和工具的执行位置](../cloud/devices.md)。会话记录仍保存在云端。
- **从云端 Pi 转到本机 Codex**。先[审阅并导入选定的上下文](personal.md)。目标服务创建一段关联的新会话。原任务和执行权限留在源服务。
