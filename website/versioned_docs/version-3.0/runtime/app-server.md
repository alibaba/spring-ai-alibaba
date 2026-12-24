---
title: "本地 App Server"
description: "配置真实模型、工作区、进程边界和本地数据目录。"
---

# 本地 App Server

App Server 在本机提供会话 API、事件流和 Web Chat。默认使用 SQLite，TypeScript 和 Pi 可以直接在 Node.js 进程中运行。先完成[源码构建](../quick-start.md)，再从仓库根目录执行下面的命令。

![App Server、内嵌执行与独立进程](/img/docs-3.0/app-server-zh.svg)

内嵌模式适合在一台机器上验证完整链路。切换到外部执行器时，客户端继续使用同一个会话入口。执行器通过独立凭据接入，服务地址和凭据的用途见[协议参考](protocol.md)。

## 服务数据与客户端配置

| 进程 | 默认目录 | 自定义目录 | 保存的内容 |
| --- | --- | --- | --- |
| App Server | 启动目录下的 `.agentrt/` | `AGENTRT_APP_HOME` | 本地 SQLite 数据库 `runtime.db` 和访问凭据 `local.env` |
| CLI 和 ACP | `~/.agentrt/` | `AGENTRT_HOME` | 连接地址、登录信息和当前会话选择 |

重启 App Server 时，使用原来的服务数据目录。如果需要从不同的项目目录启动同一个服务，可以把 `AGENTRT_APP_HOME` 设为固定的绝对路径。换一台设备时，用自己的账号连接到原服务即可，无需复制数据库。

## 连接模型

`serve` 使用模拟模型。要调用支持 OpenAI Chat Completions 的模型，先在服务进程的环境中设置 `OPENAI_API_KEY`，然后使用 `server`。下例的模型和地址可按你的服务替换。

```bash
export AGENTRT_APP_HOME="$HOME/.agentrt-project"
export OPENAI_BASE_URL=https://dashscope.aliyuncs.com/compatible-mode/v1
export AGENTRT_MODEL=qwen4-max
agentrt server --harness typescript --mode embedded
```

停止占用同一端口的演示服务，或设置 `AGENTRT_LOCAL_PORT` 并在客户端同步修改 `--url`。切换数据目录后，用新目录中 `local.env` 的用户令牌重新登录。

## 绑定项目目录

```bash
agentrt server --harness pi --workspace /path/to/project
```

将服务数据放到工作区以外。启用工作区后，内置的 TypeScript、Pi 和 Codex Agent 可以读取和搜索项目文件。`write` 和 `edit` 需要逐次批准。`--allow-shell` 会额外开放命令执行，命令继承服务账号的主机权限，可能访问工作区以外的资源。对不可信项目使用隔离的执行环境。

## 选择 Worker 运行方式

| `server --mode` | 执行位置 | 使用条件 |
| --- | --- | --- |
| `embedded` | 服务进程内部 | TypeScript 或 Pi，适合本地开发 |
| `subprocess` | 服务管理的本机子进程 | 可运行 Codex、Java 或 Node.js Worker，需安装相应依赖 |
| `remote` | 外部进程或另一台机器 | 独立启动匹配的 Worker，提供专用凭据 |

`AGENTRT_WORKERS` 可以声明多个池，优先于单个 Harness 的参数。默认 Agent 使用第一个池。下例在同一服务里启用两种运行方式。

```bash
export AGENTRT_WORKERS='[{"harness":"typescript","mode":"embedded","concurrency":4},{"harness":"pi","mode":"subprocess"}]'
agentrt server
```

Worker 运行方式与[客户端连接模式](../sdk/overview.md)相互独立。运行外部 Worker 时，确认它能访问原工作区路径，并且理解已有会话的状态格式。

已有 [Spring AI 或 AgentScope 应用](java-starters.md) 运行 Worker 时，Java 启动助手选择 `remote`。App Server 只提供本机服务和存储，避免再启动第二个 JVM。

## 连接服务和选择执行器

`agentrt connect local` 决定客户端去哪里查找会话。`agentrt server --harness pi` 决定服务如何运行 Agent。如果只需要一种内核，选一个 Harness 即可。多个业务 Agent 可以使用相同类型的执行器。已有终端助手只需要派发任务时，请看[任务委派](pi-codex.md)。
