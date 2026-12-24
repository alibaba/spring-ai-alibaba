---
title: "工作区、Skill 与 MCP"
description: "编辑工作区草稿、发布修订并将指令、Skill、工具权限绑定到新会话。"
---

# 工作区、Skill 与 MCP

Workspace 保存 Agent 运行时需要的指令、角色和工具配置。个人空间或团队空间决定谁有权管理资源。沙箱是实际执行代码和文件操作的环境。这三个概念分别回答「带什么配置」「谁能访问」「在哪里运行」。

## 编辑草稿

先用 `agentrt workspace show` 核对当前 Agent 的工作区。多份草稿可显式指定 `--workspace ID`。在本机准备 `AGENTS.md` 和 `review/SKILL.md`，后者可以采用以下格式。

```markdown
---
name: review
description: Review a proposed change and identify missing evidence.
---
Summarize the change, then list the checks that still need evidence.
```

```bash
agentrt workspace write AGENTS.md ./AGENTS.md
agentrt skill put review ./review/SKILL.md
agentrt skill list
agentrt mcp set docs "$MCP_URL"
agentrt mcp list
agentrt workspace tools
```

`MCP_URL` 应是平台可达的服务地址。不需要外部工具时略过 MCP 命令。新增 MCP 默认每次询问，明确允许自动执行后才使用 `--allow`。沙箱的命令和文件权限在工作区工具策略中单独设置。

## 发布后再绑定

```bash
agentrt workspace publish
agentrt workspace revisions
agentrt workspace adopt "$REVISION"
agentrt agent tools
agentrt new "Check workspace"
```

`publish` 生成修订，`adopt` 更新当前 Agent 对修订的绑定。两步连做可以使用 `agentrt workspace apply`。发布后仍看到旧工具时，先核对 Agent 和修订号，再创建新会话。回退时可重新采用一份已知可用的修订。

已有会话和中途恢复的任务继续使用原版本。下架工具涉及权限收回时，还要调整对应访问策略。需要为不同任务配置独立角色时，继续阅读[子任务](tasks.md)。
