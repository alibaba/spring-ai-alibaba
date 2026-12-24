---
title: "共享会话与团队权限"
description: "按参与者分配查看、协作和审批角色，发布团队配置并检查业务写入证据。"
---

# 共享会话与团队权限

同一个人换设备只需打开原会话。邀请其他人时，请先选择合适的共享边界。个人会话无法直接转成共享会话。

| 会话 | 创建方式 | 可用上下文 |
| --- | --- | --- |
| 个人 | `agentrt new` | 本人绑定的工作区、记忆、工具，可选个人设备 |
| 普通共享 | `agentrt new "Discussion" --shared` | 空白历史，沿用模型，仅开放 `request_review`，确认提议不产生业务写入 |
| 团队 | `agentrt new "Team" --team` | 所选版本显式发布的团队指令、知识和角色 |

## 让不同的人分工

所有者管理成员、渠道和任务。`viewer` 可阅读与订阅，`contributor` 还可提交和补充指令，`approver` 可查看并决定待审批事项。多个人同时响应同一待办时只有一个决定生效。每位参与者应使用自己的账号。

所有者在[邀请成员与协同审批](../sdk/collaboration.md)中选择角色与有效期。普通共享会话和团队会话都要逐人授权。平台按当前发言者校验权限，不能借用会话所有者的个人凭据。

## 给团队开放受控操作

在当前 Agent 的工作区中单独发布 `team.json`。普通共享会话不加载个人记忆、历史、Skill、MCP、设备或凭据。团队文件也只应包含允许成员共享的内容。

```json
{
  "instructions": "Delegate checks and review, then summarize both results.",
  "knowledge": "Check the change and its rollback plan.",
  "roles": {
    "research": { "instructions": "Check the shared requirements." },
    "review": { "instructions": "Propose a review issue.", "createIssue": true }
  },
  "maxParallel": 2,
  "maxModelCalls": 20,
  "timeoutSeconds": 3600,
  "reviewSeconds": 5,
  "approvalSeconds": 600
}
```

```bash
agentrt workspace write team.json ./team.json
agentrt workspace apply
agentrt new "Team review" --team
agentrt invite "$REVIEWER" approver
agentrt send "team-agent-probe"
agentrt tasks
agentrt team-audit
```

`team-agent-probe` 使用开发环境预设响应。只有启用 `createIssue` 的角色可以提议创建工单。审批人在任务树检查内容，平台在真正写入前再次校验授权。用 `team-audit` 核对操作者、决定和工单标识。工单留在所有者空间，共享会话的访问权限不包含管理工单的权限。

## 团队任务的预算和恢复

`maxParallel` 限制同时推进的分支。`maxModelCalls` 由父任务、子任务及分支重试共同消耗。多个分支同时请求最后一次额度时，只有一个能获准。`timeoutSeconds` 限制整项工作的时间，审批仍需在有效期内完成。

在[任务树](tasks.md)中先区分失败、待审批和执行结果不明。对可重试的失败分支，只重试该分支并保留成功结果。写入结果不明时先查证。授权撤销后，原任务可以核对已发生的取消，但不能再派发新的操作。
