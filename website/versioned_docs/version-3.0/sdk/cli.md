---
title: "Agent Runtime CLI"
description: "配置服务、选择会话、提交任务、检查审批、跟踪进度和关闭订阅。"
---

# Agent Runtime CLI

Agent Runtime CLI 的命令是 `agentrt`，它与 `agentrt-acp` 共享连接配置。完成[源码构建](../quick-start.md)后，在仓库根目录执行以下命令。使用发行包时，在解压目录执行相同的命令。

```bash
export PATH="$PWD/bin:$PATH"
agentrt connect local --url http://127.0.0.1:8100
sed -n 's/^AGENTRT_TOKEN=//p' .agentrt/local.env | agentrt login
agentrt --help
```

切换到托管服务时执行 `agentrt connect cloud --url "$GATEWAY"` 并[登录平台](../cloud/quick-start.md)。`agentrt --mode local list` 只对当前命令选择服务。`agentrt server --mode embedded` 中的 `--mode` 指 [Worker 运行方式](../runtime/app-server.md)。

## 安装与连接的区别

| 命令 | 影响范围 |
| --- | --- |
| `agentrt server --harness pi` | 在本地启动服务和执行器。`serve` 用模拟模型体验 |
| `agentrt install pi` 或 `agentrt install codex` | [安装委派扩展](../runtime/pi-codex.md)，需要额外指定 `--token-file` |
| `agentrt connect local` 或 `agentrt connect cloud` | 选择客户端默认连接，原有会话仍归原服务 |
| `agentrt placement` | 查看当前会话执行位置。变更前先预览、确认，下一轮生效 |

## 锁定会话

```bash
agentrt list
agentrt open "$SESSION_ID"
agentrt --session "$SESSION_ID" send "Summarize the changes" --request summary-1
agentrt --session "$SESSION_ID" receipt summary-1
agentrt --session "$SESSION_ID" status
agentrt --session "$SESSION_ID" watch
```

交互使用时，CLI 会记住当前目录中最近打开的会话。切换目录、服务或 Agent 后先检查 `status`。脚本使用显式 `--session` 和 `--json`，避免把任务提交到另一段对话。`send -f` 会跟踪目标任务，`watch` 持续跟踪会话。按 Ctrl+C 关闭本地跟踪后仍可回来查看。

查看长会话时，用 `--window` 限制恢复的轮数。`status` 读取当前视图，`watch` 继续接收事件。两者都会保留窗口之前未结束的任务。窗口大小为 1 到 250，省略时读取完整快照。

```bash
agentrt --session "$SESSION_ID" status --window 40
agentrt --session "$SESSION_ID" watch --window 40
```

打开很长的会话时，可用 `agentrt --session "$SESSION_ID" status --window 40` 查看近期任务及更早的未完成工作。查询原提交是否已受理时，使用 `receipt` 和最初的请求号。详见[断线续读](events.md)。

## 调整正在进行的工作

| 意图 | 在选中会话中执行 |
| --- | --- |
| 补充要求 | `agentrt steer "$TURN_ID" "Include tests"` |
| 同意或拒绝工具调用 | `agentrt approve "$TURN_ID" "$INTERACTION_ID"` 或将 `approve` 换成 `deny` |
| 请求终止 | `agentrt cancel "$TURN_ID"` |
| 从保存的位置续读 | `agentrt watch --cursor "$CURSOR"` |

## 配置与凭据

`AGENTRT_HOME` 默认为 `~/.agentrt`。`connect` 在其中保存连接选择。环境变量 `AGENTRT_MODE`、`AGENTRT_URL` 可覆盖保存的配置，`AGENTRT_TOKEN` 或 `AGENTRT_TOKEN_FILE` 用于非交互认证。跨环境操作推荐分开设置 `AGENTRT_HOME`，并清理旧的环境变量。不要把令牌写进命令参数、提交记录或共享终端日志。

## 跨端工作

保持原连接和会话可直接换端。`placement` 配置[个人设备与执行位置](../cloud/devices.md)，`agentrt transfer` 用于[审阅后向另一个服务复制上下文](personal.md)。
