---
title: "渠道接入与结果投递"
description: "通过私聊或自建渠道提交请求，处理重复消息、投递回执和不确定结果。"
---

# 渠道接入与结果投递

用户可以在一个渠道发起工作，在另一端审批，再回到原渠道接收状态。**任务完成和消息送达是两件事。** 前者在会话中查询，后者需要独立的投递回执。

如果只需要找回一条未读消息或处理审批，直接查看[跨会话待办](../sdk/inbox.md)。

## 钉钉与飞书私聊

在个人空间配置 Channel 和消息接收方式。生成绑定码后，用本人账号私聊机器人发送 `/bind CODE`。每位参与者分别绑定身份并取得会话权限。群聊、免登录模式和未绑定账号无法使用这些操作。

```text
/session SESSION_ID send Check progress
/session SESSION_ID status RUN_ID
/session SESSION_ID approve RUN_ID INTERACTION_ID
/session SESSION_ID reject RUN_ID INTERACTION_ID
```

外部提醒只包含状态、任务标识和查询方式。打开详情仍需平台鉴权。审批前先到任务中心检查操作对象和参数。

## 自建渠道

以会话所有者身份绑定一个固定发送者，保护输出文件中的渠道凭据。中继服务要先校验消息来源，再用绑定的发送者标识和渠道消息 ID 提交。

```bash
agentrt channel connect inbox sender_42 --out "$HOME/inbox.json"
agentrt channel send "$HOME/inbox.json" sender_42 msg_1 "Check progress"
agentrt channel status "$HOME/inbox.json"
agentrt channel watch "$HOME/inbox.json"
```

同一消息重试复用绑定、消息 ID 和原文。自建投递器可用 `claimDelivery` 领取发送权，按稳定投递 ID 发送，拿到渠道回执后再用 `ackDelivery` 确认。

## 排查未送达的通知

使用 `agentrt --session "$SESSION_ID" deliveries` 查询渠道、尝试次数和回执。

| 投递状态 | 下一步 |
| --- | --- |
| `WAITING` / `LEASED` | 等任务完成或当前发送者结束，不并发补发 |
| `RETRY` | 到 `nextAttempt` 再领取 |
| `UNCERTAIN` / `FAILED` | 先在外部渠道核对，必要时由所有者执行 `agentrt retry-delivery "$RUN_ID" --yes` |
| `DELIVERED` / `SUPPRESSED` | 停止轮询 |

补发针对已有结果。重复提交用户输入可能造成一次新的执行。
