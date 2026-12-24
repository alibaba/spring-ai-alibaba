---
title: "订阅事件与断线续读"
description: "从快照构建视图，区分实时预览和已提交事件，并安全保存阅读位置。"
---

# 订阅事件与断线续读

用户可以先在终端发起任务，再从浏览器加入。新客户端先取得当前状态，随后只消费新增变化。两端不需要彼此转发消息。

## 第一次打开

在 [TypeScript 示例](typescript.md) 的 `session` 上调用 `watch`。以下处理函数代表应用自己的渲染和存储逻辑。

```ts
const controller = new AbortController();
for await (const change of session.watch({
  fromSnapshot: true, preview: true, signal: controller.signal,
})) {
  if (change.type === "snapshot") {
    await replaceViewAndCursor(change.snapshot, change.snapshot.cursor);
  } else if (change.type === "committed") {
    await applyEventAndCursor(change.event, change.event.cursor);
  } else {
    displayPreview(change.preview);
  }
}
```

| 消息 | 如何处理 | 是否更新游标 |
| --- | --- | --- |
| `snapshot` | 整体替换视图，清空旧预览 | 使用快照自带的游标 |
| `committed` | 按序应用事件，避免重复追加同一序号 | 视图写入成功后更新 |
| `preview` | 临时展示生成中的文字或工具输出 | 否，重连后可能不会重放 |

## 重新连接

已保存完整视图时可使用 `session.watch({ cursor, signal })`。按服务地址、空间、登录身份和会话隔离缓存。游标是服务签发的不透明值，请原样传回。把 `event.seq` 当字符串保存，避免大序号丢失精度。

只有游标、缓存损坏或服务要求重新同步时，重新读取快照。视图和游标应在同一事务中更新，否则崩溃后可能跳过一条已记录位置但尚未渲染的事件。退出页面时调用 `controller.abort()` 停止订阅。要终止任务，请单独调用 [cancel](reference.md)。

## 让 SDK 保存订阅进度

持续运行的 Node.js 客户端可以用 `follow`。给每个独立视图一个固定的订阅名，重连时继续使用原名。下面沿用 `session` 和应用自己的渲染函数。

```ts
import { sessionBookmarks } from "@agentrt/agent-sdk/node";

const controller = new AbortController();
await session.follow(
  "desktop",
  sessionBookmarks,
  async update => {
    if (update.type === "preview") {
      displayPreview(update.preview);
      return;
    }
    await persistView(update);
  },
  { signal: controller.signal, preview: true },
);
```

SDK 会在处理函数成功返回后才保存快照或已提交事件的游标。`persistView` 必须等到视图可恢复再返回。若应用在保存视图后、保存游标前退出，仍可能重收最后一条事件，按序号去重即可。预览不推进游标。

CLI 中，`reference` 显示会话定位信息，`follow` 以订阅名续读。

```bash
agentrt --session "$SESSION_ID" reference
agentrt --session "$SESSION_ID" follow desktop
```

订阅进度按服务、身份凭据、空间、会话、线程和订阅名隔离。更换登录凭据后从快照重新开始。浏览器可用自己的持久化实现提供 `load(scope)` 和 `save(bookmark)`。
