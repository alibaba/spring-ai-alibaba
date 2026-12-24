# Agent SDK

Agent SDK 面向调用已部署 Agent 的应用。用 `local` 直连 App Server 或独立 Runtime 的会话接口，用 `cloud` 连接 Cloud Agents Gateway。在同一服务中用相同会话 ID 加入原对话，切换到另一服务时需要重新选择会话。

| API | [TypeScript](typescript/README.md) | [Java](java/README_zh.md) |
| --- | --- | --- |
| 建立连接 | `AgentClient.connect({mode, endpoint, token})` | `AgentConnection.local(...)` / `AgentConnection.cloud(...)` |
| 加入会话 | `client.open(sessionId)` | `connection.open(sessionId)` |
| 提交请求 | `session.submit(input, {requestId})` | `session.submit(requestId, input)` |
| 查询已受理的任务 | `session.receipt(requestId)` | `session.findTurn(requestId)` |
| 恢复最近 40 轮 | `session.snapshot(signal, true, 40)` | `session.snapshot(40)` |
| 查询更早的消息 | `session.history({direction: "backward", cursor})` | `session.historyBefore(cursor, 60)` |
| 接续进度 | `session.watch({cursor})` | `session.events(cursor, 100)` |

先保存业务请求号，再提交输入。提交超时后查回回执，重试时保持同一会话、请求号和原始内容。历史翻页使用 `historyCursor`，事件续读使用 `cursor`。更新事务完成后再保存新游标。

[runtime-ts](runtime-ts/README.md) 与 [runtime-java](runtime-java/README.md) 只封装底层协议。直接操作托管资源、版本与空间时，使用平台扩展接口，参见[会话 API 对照](../../docs/zh/sdk/reference.md)和[平台 API](../../cloud-agents/docs/api-reference.md)。
