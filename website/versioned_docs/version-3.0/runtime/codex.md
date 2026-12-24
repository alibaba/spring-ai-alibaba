---
title: "接入 Codex"
description: "用 App Server 运行 Codex 并核对同一个任务的恢复进度。"
---

# 接入 Codex

App Server 负责启动本地执行器。执行器通过标准输入输出连接原生 Codex，客户端只访问 App Server 的会话入口。

先按[快速开始](../quick-start.md)构建源码。在仓库根目录或发行包解压目录执行 `export PATH="$PWD/bin:$PATH"`，用 `agentrt --help` 检查命令是否可用。

## 准备运行环境

停止占用相同端口的演示服务，给服务进程配置 `OPENAI_BASE_URL`、`OPENAI_API_KEY` 和 `AGENTRT_MODEL`。`doctor` 检查本机依赖与身份。首次使用还没有登录时，可以先启动服务再登录。请用实际请求确认模型连通性。

```bash
agentrt doctor --harness codex
agentrt server --harness codex --mode subprocess --workspace ./project
```

本机需安装支持动态工具协议的 Codex CLI，模型服务需支持 Responses API。可用 `AGENTRT_CODEX_BIN` 选择二进制。Worker 调用 `codex app-server`。

接管时，Worker 通过 `thread/resume` 打开受管路径保存的原生 Thread。即使多个工具同名、参数相同，结果仍按调用 ID 匹配。请保留兼容的 CLI 版本。原来在其他终端中开启的任意 Codex 对话不会自动导入。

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
