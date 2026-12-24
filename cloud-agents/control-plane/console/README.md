# Console

[Cloud Agents](../../README_zh.md) · [Deployment](../../deploy/README.en.md)

## 管理与会话入口

在 `src/` 修改管理页面和 `/personal` 工作台。[Web Chat](../../../clients/web/README.md) 的源码由本地 App Server 和云端共用。构建时会生成云端的 `/chat.html`。Go 服务负责分发静态资源，浏览器通过 Gateway 调用平台接口。

在本目录运行 `npm ci` 和 `npm run dev`。从仓库根目录安装 pnpm 工作区依赖后，运行本包的 `npm run build` 可检查类型并打包两个入口。`../ui/` 是构建产物。

[首次调用 / First call](../../docs/api-quickstart.md) · [部署指南](../../deploy/README.md)

## Administration and sessions

Edit the administration UI and `/personal` workspace in `src/`. The build includes `/chat.html` from the shared [Web Chat](../../../clients/web/README.md). The Go service serves static assets. The browser reaches platform APIs through Gateway.

Run `npm ci` and `npm run dev` here. Install the root pnpm workspace dependencies before running `npm run build` here to type-check and package both entry points. The output in `../ui/` is generated.

[首次调用 / First call](../../docs/api-quickstart.en.md) · [Cloud Agents architecture](../../README.md)
