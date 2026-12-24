---
title: "邀请成员与协同审批"
description: "用各自的身份查看进展、补充指令、处理审批和撤回授权。"
---

# 邀请成员与协同审批

自己换设备时，登录原账号就能打开会话。邀请同事时，让对方用自己的身份加入。每个人都能看到获准查看的进度，能执行哪些操作取决于各自的角色。

## 创建可共享的会话

以下步骤使用[已登录 Cloud Agents 的 CLI](../cloud/quick-start.md)。个人会话不能直接转成共享会话。选择普通共享会话，从空白历史开始讨论。需要使用团队发布的角色和业务工具时，请先配置[团队权限](../cloud/collaboration.md)并用 `--team` 创建会话。

```bash
agentrt new "Discussion" --shared
agentrt invite "$AUTHOR" contributor --days 7
agentrt invite "$REVIEWER" approver
agentrt members
```

将变量设为要邀请的成员标识。只需旁观时，授予 `viewer`。邀请默认有效期为 7 天，最长 90 天。调整角色或期限时重新发起邀请。

## 一起推进任务

1. 所有者把会话 ID 交给成员。每个人登录同一服务，用 `agentrt open "$SESSION_ID"` 或 Web Chat 打开共享会话。
2. 协作者用 `send` 提交新问题，或用 `steer` 向当前任务追加要求。其他成员通过 `watch` 观察变化。
3. 审批人核对原工具调用和参数后决定是否批准。若另一端已经处理，先刷新[待办](inbox.md)。同一审批项只接受一次有效决定。

使用 `agentrt revoke "$USER_ID" --yes` 撤回授权，用户 ID 取自 `members`。撤权会断开对方的渠道，已经下载的内容无法收回。普通共享会话只允许演示审核工具。要在本机体验不同身份的审批，请按 [Web Chat 的本地演示](web-chat.md)操作。
