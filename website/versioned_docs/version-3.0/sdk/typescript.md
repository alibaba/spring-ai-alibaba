---
title: "TypeScript SDK"
description: "创建和重开会话，关联业务请求，在回执丢失时找回同一 Turn。"
---

# TypeScript SDK

应用通过 `@agentrt/agent-sdk` 连接本地 App Server 或 Cloud Agents。按[快速开始](../quick-start.md)构建后，可以在仓库根目录直接运行下面的脚本。示例从 `AGENTRT_TOKEN` 读取用户令牌。

## 创建会话并提交

将以下代码保存成 `session.mjs`。示例从环境读取可选的会话 ID，便于验证断开连接后重新打开的行为。

```js
import { AgentClient } from "@agentrt/agent-sdk";

const client = await AgentClient.connect({
  mode: "local",
  endpoint: "http://127.0.0.1:8100",
  token: process.env.AGENTRT_TOKEN,
});
const session = process.env.SESSION_ID
  ? client.open(process.env.SESSION_ID)
  : await client.createSession({ agentId: "review", title: "SDK demo" });

const requestId = "sdk-demo-1";
console.log({ sessionId: session.sessionId, requestId });
const previous = await session.receipt(requestId);
const result = previous.found
  ? previous.result
  : await session.submit("build", { requestId });
console.log({ turnId: result.turnId });
console.log((await session.snapshot()).turns);
```

```bash
export AGENTRT_TOKEN="$(sed -n 's/^AGENTRT_TOKEN=//p' .agentrt/local.env)"
node session.mjs
SESSION_ID='replace-with-printed-id' node session.mjs
unset AGENTRT_TOKEN
```

两次打印的 `turnId` 应当相同。生产应用在发送前将 `sessionId` 和 `requestId` 关联到业务记录。网络超时先查回执，查不到时才用相同标识和原输入重试。用户发起新请求时生成新的标识。

展示长会话时，把 `fromSnapshot: true, includeMessages: true, windowSize: 40` 传给 `session.watch`。用 `historyCursor` 按需加载更早的消息，读取下一页时保持实时订阅。完整示例见[订阅事件](events.md)。

## 切换到托管服务

```ts
const cloud = await AgentClient.connect({
  mode: "cloud", endpoint, token, tenant, namespace,
});
const shared = await cloud.createSession({
  agentId, title: "Release review", collaborative: true,
});
await shared.share(username, "approver");
```

使用[已发布的 Agent](../cloud/agents.md) 和该空间的凭据。`client.cloud`、`session.cloud` 提供平台扩展，本地连接对应的值为 `undefined`。通过 [watch](events.md) 追踪后续变化。
