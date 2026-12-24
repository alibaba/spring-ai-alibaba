# Web Chat

本地服务和托管平台使用同一份 [Web Chat 源码](src/chat.ts)。本地打开 [App Server](http://127.0.0.1:8100/)，云端打开 Gateway 的 `/chat.html`。浏览器使用当前站点的用户身份。`/personal` 是平台提供的工作台，包含团队、设备和资源管理。

- 列表分批读取会话摘要，每次最多 100 个。
- 打开会话时加载最近 40 轮和更早的未完成任务。向前查看历史时每页读取 60 条消息。返回实时会话可以看到期间收到的更新。
- 预览文本只用于即时展示，最终进度取自已提交状态。查看权限失效后清空视图。

## 构建与验证

在仓库根目录执行 `pnpm run build` 生成本地资源。安装 Console 依赖后运行 `pnpm run build:console` 构建平台页面与聊天资源。只更新云端聊天资源时运行 `node clients/web/build.mjs --cloud`。部署时由宿主提供同源页面和 API。

安装 Console 的 Playwright Chromium 后，运行 `node --test tests/runtime/deploy/chat.mjs` 验证跨窗口审批、断线、撤权和历史翻页。

[用户指南](../../docs/zh/sdk/web-chat.md) · [事件流](../../docs/zh/sdk/events.md) · [English](../../docs/en/sdk/web-chat.md)
