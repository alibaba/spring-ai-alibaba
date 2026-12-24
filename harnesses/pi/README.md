# Pi Harness

`@agentrt/pi` · [框架选型](../README.md) · [接入指南](../../docs/zh/runtime/pi.md) · [English](../../docs/en/runtime/pi.md)

本地 App Server 可以内嵌 Pi，Cloud Agents 使用独立的 [Pi Worker](../../workers/agent/README.md)。两种部署都从已提交的原生消息、工具结果和压缩摘要恢复。

准备模型连接和已授权的项目目录，从仓库根目录运行以下命令。

```sh
agentrt doctor --harness pi
agentrt server --harness pi --mode embedded --workspace ./project
```

接管时保留执行绑定和工作区。扩展私有的内存数据需要扩展自行保存。从现有 Pi 会话发起独立任务可使用[委派工具](../delegation/README.md)。
