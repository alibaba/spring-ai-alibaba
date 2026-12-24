---
title: "接入 Pi"
description: "用 App Server 运行 Pi 并核对同一个任务的恢复进度。"
---

# 接入 Pi

App Server 在同一个 Node.js 进程中加载 Pi，适合本地编码和文件工具。独立运行时可以自行配置模型和工作目录。需要团队发布和授权时，也可以选择[托管 Pi](../cloud/agents.md)。

先按[快速开始](../quick-start.md)构建源码。在仓库根目录或发行包解压目录执行 `export PATH="$PWD/bin:$PATH"`，用 `agentrt --help` 检查命令是否可用。

## 准备运行环境

停止占用相同端口的演示服务，给服务进程配置 `OPENAI_BASE_URL`、`OPENAI_API_KEY` 和 `AGENTRT_MODEL`。`doctor` 检查本机依赖与身份。首次使用还没有登录时，可以先启动服务再登录。请用实际请求确认模型连通性。

```bash
agentrt doctor --harness pi
agentrt server --harness pi --mode embedded --workspace ./project
```

`./project` 应指向已存在的授权目录。Pi 在服务进程内运行，使用兼容 Chat Completions 的模型。恢复时，Worker 用提交过的消息、工具结果和压缩摘要重建上下文。更新项目指引或 Skill 后，新开会话加载新内容。任意扩展的私有内存需要由扩展自行管理。

## 提交并找回任务

另开终端，在相同目录再次执行 `export PATH="$PWD/bin:$PATH"`。[登录本地服务](../sdk/cli.md)后发起请求。

```bash
agentrt --agent default new "Project review"
agentrt --agent default send "List the top-level files" --request files-1
agentrt --agent default receipt files-1
agentrt --agent default status
```

重启服务后用相同数据目录、授权目录和 Harness 重新连接。用原会话 ID 和 `receipt files-1` 查回原 Turn。若工具仍在等审批，请处理原审批项。生产上也可以由部署系统启动[外置 Worker](deployment.md)。

如果只想从当前助手发起后台工作，改用[任务委派](pi-codex.md)。
