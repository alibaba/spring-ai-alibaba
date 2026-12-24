---
title: "从另一个客户端接手任务"
description: "在 CLI 找回请求，在浏览器或编辑器打开同一会话，验证任务身份和进度。"
---

# 从另一个客户端接手任务

在同一服务上，CLI、Web Chat、编辑器和 SDK 都可以参与一段会话。要验证这一点，先选择一个服务，保留它返回的会话 ID 和请求号。

## 1. 选择一个起点

| 当前环境 | 在哪里发起 | 原请求号 |
| --- | --- | --- |
| 本地 App Server | 做到[快速开始](../quick-start.md)的第二步，任务停在等待审批 | `demo-1` |
| Cloud Agents | 完成[托管会话](../cloud/quick-start.md)的 CLI 操作，按 Ctrl+C 停止观察 | `task-001` |

以下命令使用[已登录的 CLI](cli.md)。将 `SESSION_ID` 和 `REQUEST_ID` 设置为刚才的值。切换到另一个终端时，需要使用相同的服务地址、账号、空间和客户端配置目录。

```bash
agentrt --session "$SESSION_ID" receipt "$REQUEST_ID"
agentrt --session "$SESSION_ID" status
agentrt --session "$SESSION_ID" watch
```

## 2. 在浏览器接手

进入[对应服务的 Web Chat](web-chat.md)。本地演示用原用户令牌登录，云端可在工作台打开原对话。找到相同的会话和任务，检查最新状态。若仍等待审批，核对工具名、参数与执行环境，再作决定。已完成的任务可以直接查看结果。

## 3. 回到终端核对

停止 `watch` 后再次查询回执。应当看到相同的任务标识，状态会反映刚才的操作。在编辑器中使用 [ACP](acp.md) 的 `session/load`，或在业务应用中使用 [Client SDK](reference.md) 的 `open`，也可以回到这段会话。

查看进度无需重新发送问题。要影响正在进行的任务，用 `steer`。要排入下一个问题，用新的请求号提交。要邀请其他人参与，请按[共享会话指南](collaboration.md)授权。
