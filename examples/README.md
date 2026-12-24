# 示例入口

| 想验证的行为 | 示例 | 需要的服务 |
| --- | --- | --- |
| 用两个 JVM 交接同一项待审批任务 | [Spring AI 与 AgentScope Java](runtime/native-java/README.md) | 示例启动本地 Runtime |
| 用代码提交请求和观察结果 | [Node.js](runtime/client.mjs) · [Java](runtime/Chat.java) | App Server 或独立 Runtime |
| 用另一个 Java 进程接入已有托管会话 | [PersonalChat.java](managed/PersonalChat.java) | Cloud Agents Gateway 和可访问的会话 |
| 让执行器连接工具环境 | [Hands 配置](runtime/hands.json) · [设备配置](runtime/device-agent.json) | 对应的执行环境和授权 |

## 直连 App Server

按[快速体验](../README.md#快速体验)构建并启动 `agentrt serve`。在另一个终端从仓库根目录运行以下命令。

```sh
AGENTRT_TOKEN="$(sed -n 's/^AGENTRT_TOKEN=//p' .agentrt/local.env)" \
  node examples/runtime/client.mjs "Hello"
```

保留返回的会话和请求 ID。再次执行时用 `AGENTRT_SESSION` 指定已有会话，用 `AGENTRT_REQUEST` 和相同输入重试原请求。提交新问题时换用新的请求 ID。

上述直连示例使用底层协议客户端。如果应用还需切换到托管平台，请看[统一 Agent SDK](../sdk/agent/README.md)。
