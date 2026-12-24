---
title: "跨会话待办与通知"
description: "查找需要处理的任务，沿子任务返回原会话，区分审批、已读和投递回执。"
---

# 跨会话待办与通知

在 Cloud Agents 中，一项工作可能由多个子 Agent 并行推进。用户可以从统一待办查看哪些分支需要自己处理，无需逐个打开会话。

## 从待办找到原任务

```bash
agentrt recent --unread --limit 20
agentrt inbox --pending --limit 20
agentrt inbox watch
```

`recent` 用于查找有新进展的会话。`inbox` 聚合需要处理的操作。业务待办使用 `agentrt inbox business`。查询下一页时，将返回的游标交给 `--after`，保留相同的筛选条件。会话列表、待办列表和会话事件的游标各自独立。

## 只处理需要决定的分支

从待办取出会话和根任务标识，用下面的命令检查任务树。确认对应子任务仍在等待，检查调用内容、环境与自己的权限后再执行第二条命令。

```bash
agentrt --session "$SESSION_ID" tasks "$ROOT_TURN"
agentrt --session "$SESSION_ID" task approve "$TASK_ID" "$INTERACTION_ID"
```

审批会推进对应的分支。父任务何时收到结果，取决于它是在[等待子任务还是接收后台汇报](../cloud/tasks.md)。标记消息已读只影响提醒。

## 在其他渠道接收结果

钉钉或飞书私聊需要先[绑定渠道身份](../cloud/channels.md)。提醒可能只包含任务标识和状态，查看详情仍需授权。如果会话已有结果却没有收到通知，先查投递回执。重新发送原始问题可能发起第二项任务。
