# TypeScript Agent SDK

`@agentrt/agent-sdk` 是 CLI、Web Chat 和 ACP 共用的会话客户端。以下片段假定服务已运行，调用方已提供地址、用户令牌、会话 ID 和业务请求号。

```ts
import { AgentClient } from "@agentrt/agent-sdk";

const client = await AgentClient.connect({ mode: "local", endpoint, token });
const session = client.open(sessionId);
const { turnId } = await session.submit(input, { requestId });

for await (const update of session.watch({
  fromSnapshot: true, includeMessages: true, windowSize: 40,
  preview: true, signal,
})) {
  if (update.type === "snapshot") await replaceView(update.snapshot);
  if (update.type === "committed") await applyEvent(update.event);
  if (update.type === "preview") showDraft(update.preview);
}
```

连接托管服务时改用 `mode: "cloud"`，地址指向 Gateway。平台的 Run 标识映射成统一的 `turnId`。`client.cloud` 和 `session.cloud` 提供托管扩展。

- `replaceView` 保存快照及其游标。`applyEvent` 按序号去重，在同一事务中应用事件并保存游标。
- `showDraft` 只更新临时展示。预览可能被丢弃，不能推进已处理位置。
- `signal` 中止订阅。需要停止任务时单独提交取消操作。

[统一连接](src/client.ts) · [托管实现](src/managed.ts) · [可运行示例](../../../docs/zh/sdk/typescript.md) · [断线续读](../../../docs/zh/sdk/events.md) · [English](../../../docs/en/sdk/typescript.md)
