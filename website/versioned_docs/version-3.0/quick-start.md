---
title: "快速开始"
description: "使用本地模拟模型创建任务，重启服务并从浏览器批准同一个 Turn。"
---

# 快速开始

用两个终端和一个浏览器完成一次恢复实验。演示使用内置模型和工具，无需模型密钥、Java 或 Docker。准备 Node.js 22.19+、pnpm 11.22 和 Git。

> 本文档面向 3.0 开发版本。Java 原生示例、CLI 委派和设备推理等功能取决于源码版本，使用前请对照对应指南检查依赖。

## 1. 启动 App Server

3.0 对应[独立源码分支](https://github.com/alibaba/spring-ai-alibaba/tree/feat/durable-runtime-standalone)。如果已有该分支的检出目录，直接从安装依赖开始。以下命令适用于 Bash 或 Zsh。

```bash
git clone --single-branch --branch feat/durable-runtime-standalone \
  https://github.com/alibaba/spring-ai-alibaba.git agent-runtime
cd agent-runtime
pnpm install --frozen-lockfile
pnpm run build
export PATH="$PWD/bin:$PATH"
agentrt serve
```

看到 `Runtime http://127.0.0.1:8100` 后保留终端。默认数据在 `.agentrt/runtime.db`，本地身份凭据在 `.agentrt/local.env`。不要把这个目录提交到仓库。

## 2. 创建会话并提交任务

第二个终端进入同一仓库根目录。将 `bin` 加入当前终端的 `PATH` 后，就可以使用 Agent Runtime CLI（`agentrt`）。`AGENTRT_HOME` 单独保存这个实验的客户端配置。

```bash
export PATH="$PWD/bin:$PATH"
export AGENTRT_HOME="$PWD/.agentrt/client"
agentrt connect local
sed -n 's/^AGENTRT_TOKEN=//p' .agentrt/local.env | agentrt login
agentrt --agent review new "Recovery demo"
agentrt --agent review send "build" --request demo-1
agentrt --agent review status
```

记下提交返回的 `sessionId` 和 `turnId`。`review` 需要先批准 `build` 工具。等状态变为 `waiting`、出现审批项，再进行下一步。如果任务仍在运行，重复 `status` 即可。

## 3. 重启并从另一端接手

在第一个终端按 Ctrl+C，保留工作目录和数据库，再次运行启动命令。

```bash
agentrt serve
```

打开 [Web Chat](http://127.0.0.1:8100/)，在本机用 `.agentrt/local.env` 中的 `AGENTRT_TOKEN` 登录。打开 **Recovery demo**，检查工具参数，批准这次调用。无需再发送一次 `build`。

## 4. 核对结果

批准操作后，工具可能仍在运行。若状态仍为 `waiting`，稍后再查 `status`，无需再次批准或提交。

```bash
agentrt --agent review receipt demo-1
agentrt --agent review status
```

回执中的 `result.turnId` 与第一次提交一致，最终状态为 `succeeded`。在同一会话原样重复第二步的 `send` 命令，仍会得到原任务的回执。重新执行 `new` 会创建另一段会话。

## 为什么重启后还是同一个任务？

[Durable Session](runtime/sessions.md) 保存了提交回执，[Durable Execution](runtime/scheduling.md) 记录了正在等待审批的工具调用。重启后，审批仍对应原调用。兼容的执行实例接手这个 Turn，继续处理余下的步骤。

接下来可以[接入自己的框架](runtime/harnesses.md)、[连接真实模型](runtime/app-server.md)、[用 TypeScript 读取会话](sdk/typescript.md)，或[创建托管会话](cloud/quick-start.md)。
