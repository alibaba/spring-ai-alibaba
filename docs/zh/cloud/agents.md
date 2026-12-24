---
title: "Agent 定义与版本"
description: "理解 Agent 版本、执行环境和模型绑定如何影响新旧会话。"
---

# Agent 定义与版本

发布者配置指令、模型、工具和默认环境。平台将固定的 Pi 版本写入 Agent 定义。发布版本让多人使用同一份配置，也让一个运行数天的任务始终能找到兼容的执行器。

## 检查实际选择

```bash
agentrt agents
agentrt environments
agentrt --agent "$AGENT_ID" agent show
agentrt --agent "$AGENT_ID" versions
agentrt --agent "$AGENT_ID" agent tools
agentrt new "Pinned session" --agent "$AGENT_ID" --version "$VERSION" --environment "$ENV_ID"
```

未指定 Agent 时，CLI 优先使用 `AGENTRT_AGENT`，随后查找个人默认项或唯一可用项。有多个候选时显式传入 `--agent`。环境决定工具在哪里运行，工作区版本决定可用的文件、Skill 和 MCP 配置。

## 修改与发布

在控制台编辑 Agent，或将读到的 `version` 与待修改字段写入 JSON 文件，用 `agentrt agent update changes.json` 更新当前 Agent。出现版本冲突时重新读取并合并修改。文件和工具变更还需[发布并应用工作区](workspace.md)。

已有会话保留创建时的版本。新开会话查看效果，原有待审批任务仍按原工具定义继续。权限随当前授权变更，固定版本不会永久授予某项访问权。

## 托管 Pi

Cloud Agents 为新定义固定使用 Pi 1.10.0。开发者选择模型、指令、工具和环境，平台写入并校验执行内核版本。编辑定义时省略 `harness`。不兼容的内核选项会被拒绝。旧定义需要用托管版本重新发布并新建会话，未结束的旧任务应保留兼容部署直至完成。

自行运行 [Spring AI、AgentScope 或 Codex](../runtime/harnesses.md) 可接入独立 Runtime。若希望把个人会话中兼容的 Pi 模型步骤交给设备，请审阅[执行位置](devices.md)。
