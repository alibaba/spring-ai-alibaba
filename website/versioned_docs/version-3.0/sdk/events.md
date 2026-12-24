---
title: "订阅事件与断线续读"
description: "从快照构建视图，区分实时预览和已提交事件，并安全保存阅读位置。"
---

# 订阅事件与断线续读

用户可以先在终端发起任务，再从浏览器加入。新客户端先取得当前状态，随后只消费新增变化。两端不需要彼此转发消息。

![多客户端独立恢复阅读进度](/img/docs-3.0/subscriptions-zh.svg)

下文介绍客户端的处理方式。服务端的读取合并、预览与限流见[多副本订阅与长会话恢复](../runtime/subscriptions.md)。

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

## 打开长会话

如果首屏只需要最近的工作，可以在上面的 `watch` 选项中加入 `windowSize: 40, includeMessages: true`。也可以单独取快照，按需加载更早的消息。

```ts
const view = await session.snapshot(controller.signal, true, 40);
if (view.historyCursor) {
  const older = await session.history({
    direction: "backward", cursor: view.historyCursor, limit: 60,
  });
  prependMessages(older.items.slice().reverse());
}
```

`windowSize` 可取 1 到 250。快照包含最近指定数量的 Turn 和更早仍在处理或等待的 Turn，所以久未处理的审批仍然可见。Runtime 在请求消息时还会读取最近至多两倍窗口大小的消息。省略窗口参数可以获取完整快照。

**事件和历史各用一个游标。** 用 `view.cursor` 订阅快照之后发生的变化，用 `view.historyCursor` 向前翻页。历史页按从新到旧返回，下一页使用 `older.cursor`，游标为空时停止。翻看历史不改变实时订阅的位置。

## 多端订阅与慢连接

每个终端独立保存自己已经处理的位置。断线后 SDK 可以连接同一服务的其他副本，从最后一条已处理的事件继续。服务端优先使用 `Last-Event-ID`，其次使用查询参数 `cursor`。事件已过保留期时，SDK 会按原窗口重新读快照，再从快照位置续订。此时可以恢复当前业务状态，已清理的中间事件无法逐条回放。

网络拥塞时，实时预览可能被丢弃。Runtime 会暂停为慢连接读取下一页，持续写入阻塞 15 秒后断开该连接。其他终端和正在执行的任务可以继续。应用应在处理完当前更新后再读取下一条，避免把事件无限堆积在内存里。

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
