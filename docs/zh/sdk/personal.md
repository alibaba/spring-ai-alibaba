---
title: "跨端接续与上下文迁移"
description: "在不同终端共用会话，独立选择推理和工具位置，需要更换服务时审阅并导入文本上下文。"
---

# 跨端接续与上下文迁移

选择新的客户端、执行位置或服务时，先确认会话保存在哪里。CLI 适合提交和控制请求，Web Chat 适合查看进度、审批与协作，ACP 把对话带进编辑器。客户端使用会话 API，共享服务端保存的进度。

| 想完成的事 | 操作 | 哪些内容保留 |
| --- | --- | --- |
| 从另一台设备继续对话 | 连接同一服务，用获授权的身份打开同一会话 | 原 Turn、审批、已确认的输出和工具结果 |
| 让云端 Agent 使用本机文件，或让设备执行推理步骤 | 在[个人设备](../cloud/devices.md)上运行设备进程，审阅并更新 `placement` | 会话和执行日志仍在云端，配置作用于后续 Turn |
| 从本地切到云端入口 | `agentrt connect cloud` 或单次使用 `--mode cloud` | 只切换连接。两个服务分别管理会话、凭据、游标和 ID |
| 将选定的历史交给另一个服务或 Harness | 导出、审阅并导入文本 | 目标创建新会话，保留来源和所选文本 |

## 继续同一个任务

完成 [CLI 配置](cli.md)或[云端登录](../cloud/quick-start.md)。从终端发起请求，之后可以关闭观察窗口。

```bash
agentrt --mode cloud --session "$SESSION_ID" send "Review the notes" --request review-1
agentrt --mode cloud --session "$SESSION_ID" receipt review-1
agentrt --mode cloud --session "$SESSION_ID" watch
```

另一端用同一账号或获授权的协作者身份打开原会话。先读快照再关注新事件。已保存阅读位置的客户端可以从自己的游标续读。断线重连不会重复调用工具。使用共享会话时，平台按发言者与角色检查可执行的操作。个人设备的执行位置设置只适用于符合条件的私有根会话。

## 审阅后跨服务导入

先分别登录源服务和目标服务。使用各自保存的连接配置，清理会覆盖目标地址或身份的环境变量。示例把本地已完成的问答交给一个云端 Agent。

```bash
agentrt transfer export "$LOCAL_SESSION" --mode local --last 4 --out review.json
agentrt transfer inspect review.json
```

检查来源、问题、回答、摘要和附件文本。文件可能包含敏感数据。即使凭据检测没有报错，也要人工确认内容可以发送给目标服务及其模型。若有疑问，缩小选择范围并导出到新文件。确认后，把审阅过的 `digest` 值赋给 `DIGEST`，将目标服务中的 Agent ID 赋给 `CLOUD_AGENT`。

```bash
agentrt transfer import review.json --mode cloud --agent "$CLOUD_AGENT" \
  --confirm "$DIGEST" --request review-import-1
```

保留返回的目标 `sessionId`。导入时不会启动推理或执行工具。首次提交新请求才把导入文本作为参考上下文交给目标 Agent。发生网络重试时继续用相同文件、请求号和目标 Agent。

- 仅拥有者可操作已空闲、权限有效的私有会话。云端要求用户登录。目标需要全新的空会话。
- 默认选择主线程最近 8 个成功 Turn，可用 `--last N` 或重复 `--turn ID`，最多 32 个。可改用 `--summary-only --summary "..."`，也可附加 `--text NAME=FILE`，最多 16 份文本，整个上下文不超过 96 KiB。
- 来源信息与所选文本会传到目标服务。原生 Thread、检查点、运行中的工具、审批、成员权限和凭据不会作为可执行状态迁移。

## 在应用中使用

`AgentClient` 的本地与云端连接均可导出和导入。使用[TypeScript SDK](typescript.md)建立两个独立连接。把预览完整交给用户审阅，再提交用户确认过的摘要值。

```ts
const preview = await local.open(localId).exportContext({ limit: 4 });
const approvedDigest = await reviewWithUser(preview);
const imported = await cloud.importSession(preview, {
  agentId: cloudAgentId,
  requestId: "review-import-1",
  confirmedDigest: approvedDigest,
});
```

`reviewWithUser` 由应用提供。校验失败时重新审阅，避免沿用过期的确认。切换推理或工具的执行位置使用云端会话的 `placement()` 与 `configurePlacement()`，详见[个人设备指南](../cloud/devices.md)。
