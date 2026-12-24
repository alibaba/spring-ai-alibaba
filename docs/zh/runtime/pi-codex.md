---
title: "受管运行与 CLI 委派"
description: "用 App Server 启动 Harness，或从已有终端委派任务，了解两条路径如何恢复。"
---

# 受管运行与 CLI 委派

如果希望模型选好工具后即使进程退出，另一个实例仍能拿到这次选择，使用**受管运行**。如果只想从正在使用的助手发出一个可以独立运行的任务，使用**任务委派**。

| 比较项 | 受管运行 | 任务委派 |
| --- | --- | --- |
| 谁启动推理循环 | App Server 启动 Worker，Worker 加载 Pi 或启动 Codex | 用户启动原来的助手，目标服务另有执行器 |
| Runtime 看到什么 | 已提交的推理步骤、工具意图、审批与结果 | 显式委派的任务及其后续请求 |
| 回到哪里继续 | 打开原服务的会话和 Turn | 从原助手或终端查回被委派的任务 |

先按[快速开始](../quick-start.md)构建源码。在仓库根目录或发行包解压目录执行 `export PATH="$PWD/bin:$PATH"`，用 `agentrt --help` 检查命令是否可用。

## 让 App Server 运行 Agent

### Pi

[让 App Server 内嵌 Pi](pi.md)，通过已提交的消息和工具结果重建上下文。

### Codex

[使用本地 Codex CLI](codex.md)，通过保存的原生 Thread 接管后续步骤。

### 提交并找回任务

另开终端，在相同目录再次执行 `export PATH="$PWD/bin:$PATH"`。[登录本地服务](../sdk/cli.md)后发起请求。

```bash
agentrt --agent default new "Project review"
agentrt --agent default send "List the top-level files" --request files-1
agentrt --agent default receipt files-1
agentrt --agent default status
```

重启服务后用相同数据目录、授权目录和 Harness 重新连接。用原会话 ID 和 `receipt files-1` 查回原 Turn。若工具仍在等审批，请处理原审批项。生产上也可以由部署系统启动[外置 Worker](deployment.md)。

## 在已有助手中委派任务

运行 `agentrt --help`，确认当前构建列出了 `install` 和 `delegated`。缺少这些命令的版本可以先使用上面的受管运行方式。

准备一个可访问的 Runtime 和有权使用目标 Agent 的用户令牌。将**单个用户令牌**保存到 `TOKEN_FILE` 指向的私有文件，Unix 权限设为 `600`。不要直接交给插件包含管理和执行凭据的 `local.env`。

```bash
agentrt doctor --entry delegate --harness pi --token-file "$TOKEN_FILE"
agentrt install pi --token-file "$TOKEN_FILE" --agent default
```

使用 Codex 时把两处 `pi` 换为 `codex`。目标服务不在默认地址时，在命令中指定 `--url`。重新打开助手，Pi 加载扩展，Codex 加载 MCP 服务。通过 `agentrt_start` 发起任务，`agentrt_status` 查询，`agentrt_follow_up` 追问，`agentrt_cancel` 取消。

关闭助手后，目标服务继续处理已受理的任务。可在 Pi 使用 `/agentrt-tasks`，也可在命令行先列出任务，再凭原会话标识查回结果。

```bash
agentrt delegated --token-file "$TOKEN_FILE"
agentrt delegated "$SESSION_ID" --token-file "$TOKEN_FILE"
```

要让助手调用 JVM 中的业务方法，请看 [Java Hands](tools.md)。要在不同服务间带走部分对话，请先[审阅上下文](../sdk/personal.md)。
