---
title: "子任务、触发器与待办"
description: "将工作分给多个子 Agent，选择等待或后台汇报，设置触发条件并管理跨会话待办。"
---

# 子任务、触发器与待办

主 Agent 可以把多个相对独立的问题交给不同角色，再基于各自的结果作出决定。平台为子任务保存父子关系、执行状态和审批项。用户在任务树中就能看到哪个分支仍在等人。

## 定义和使用角色

在个人 Agent 工作区中准备 `review.md`。明确列出允许使用的工具，`tools: []` 可关闭业务工具。默认使用隔离工作区。

```markdown
---
description: Check whether the evidence meets the acceptance criteria
tools: [request_review]
workspace:
  mode: isolated
---
List missing evidence. Ask for a decision when necessary.
```

```bash
agentrt subagent put review ./review.md
agentrt subagent list
agentrt workspace apply
agentrt new "Acceptance checks"
agentrt send "Ask review to inspect the acceptance criteria."
agentrt tasks
```

同样方式可以注册更多角色。是否并行调用由主 Agent 的指令和模型决定，需要支持多工具调用。团队会话按[已发布的团队配置](collaboration.md)选择角色。

| 方式 | 父任务与结果 | 取消范围 |
| --- | --- | --- |
| `agent__review` 等角色工具 | 每个子任务独立执行，原 Turn 收齐各分支结果后汇总，单个失败保留为该分支结果 | 取消父任务会通知关联的运行中子任务 |
| `start_job` 后台任务 | 先返回任务 ID。原会话可继续接单，完成后排入一个新的汇报 Turn | 需要单独取消后台任务 |

## 主动触发

在目标会话中选择一种触发方式。以下命令会创建真实的任务来源，用完后逐个停用。

```bash
agentrt trigger once "$ISO_TIME" "Prepare a summary"
agentrt trigger interval 3600 "Check for changes"
agentrt trigger event "Review the incoming update"
agentrt trigger list
agentrt trigger fire "$TRIGGER_ID" "$EVENT_ID" "Updated requirements"
agentrt trigger disable "$TRIGGER_ID" --yes
```

一次性时间使用带时区的 ISO 时间。周期以秒为单位，服务中断期间错过的多个周期合并补触发一次。`fire` 适用于事件触发器，重试时复用来源事件 ID 和原输入。停用后，已受理的任务仍需单独处理。

## 跨会话处理待办

平台将需要审批的子任务关联到根会话。用户可以从[统一待办](../sdk/inbox.md)定位未决分支、处理审批并回到任务树。外部通知的投递回执请在[渠道管理](channels.md)中核对。
