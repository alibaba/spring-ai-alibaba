# Agent Runtime CLI

在仓库根目录构建后运行 `export PATH="$PWD/bin:$PATH"`。首次使用可按[快速开始](../../docs/zh/quick-start.md)启动服务并登录。以下命令用于已经打开的会话。

```bash
agentrt list
agentrt open "$SESSION_ID"
agentrt send "检查当前进度" --request progress-1
agentrt receipt progress-1
agentrt status --window 40
agentrt watch --window 40
```

`status` 读取一次当前视图，`watch` 持续观察。`follow desktop` 使用具名订阅保存进度。终止观察不会取消 Turn。为每次新的业务请求选择新的请求号，重试相同请求时保留原号。

[连接配置](src/index.ts) 按 `local` 和 `cloud` 选择服务。[通用命令](src/session.ts) 处理提交、观察和控制。平台专有的工作区、记忆与团队命令在 [personal.ts](src/personal.ts)。CLI 与 ACP 共用 `AGENTRT_HOME`，默认 `~/.agentrt`。

[完整用法](../../docs/zh/sdk/cli.md) · [English](../../docs/en/sdk/cli.md)
