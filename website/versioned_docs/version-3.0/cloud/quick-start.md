---
title: "创建第一个托管会话"
description: "从个人工作台或 CLI 初始化 Agent，提交请求并在另一端继续。"
---

# 创建第一个托管会话

准备一个已启用登录的 Gateway 地址、平台账号和可用模型。没有现成环境时，先按[自部署指南](deployment.md)启动本地平台。示例中的地址均指向本机 Gateway。

## 从浏览器开始

打开 `http://127.0.0.1:18080/personal`，登录后选择「创建个人 Agent」。平台准备个人 Agent、默认环境、独立记忆库和已发布的工作区。在 Agent 设置中检查模型与工具，然后新建会话。若已经通过 CLI 初始化，直接打开已有 Agent。

## 从 CLI 开始

使用[已构建的 CLI](../sdk/cli.md)，将 `USER_NAME` 和 `PASSWORD_FILE` 设为本人账号和受保护的密码文件路径。若上一节使用了本地 App Server，请先清除旧的连接覆盖值。

```bash
unset AGENTRT_MODE AGENTRT_URL AGENTRT_TOKEN AGENTRT_TOKEN_FILE
agentrt connect cloud --url http://127.0.0.1:18080
agentrt login --user "$USER_NAME" < "$PASSWORD_FILE"
agentrt spaces
agentrt init
agentrt agent show
agentrt new "First cloud session"
agentrt send "Summarize the current task" --request task-001
agentrt watch
```

`init` 在个人空间查找或创建 `personal-default`，重复执行会保留已有配置。开发环境使用固定响应模型，适合验证请求是否跑通。需要自然语言推理时，请管理员先配置真实模型路由，再选择对应别名。

## 从另一端继续

在浏览器刷新会话列表，用同一身份打开 **First cloud session**。在 CLI 按 Ctrl+C 停止跟踪，用 `agentrt receipt task-001` 找回任务，再用 `agentrt status` 对照浏览器。需要调整正在执行的任务时使用 `steer`，下一项独立工作再用 `send`。

如果看不到会话，依次核对 Gateway、用户、租户和命名空间。团队空间可以指定 `--tenant` 与 `--namespace`。跨应用接入可直接使用[会话 HTTP API](api.md)。
