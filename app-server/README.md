# Agent App Server

App Server 在本机组装 Runtime、Worker 和 Web Chat。它让你从一个进程开始，在保留会话数据的前提下验证退出、重启和重新接管。

![App Server 的进程边界与 Worker 连接](../docs/assets/app-server-zh.svg)

## 启动并接手会话

从仓库根目录执行 `pnpm install --frozen-lockfile` 和 `pnpm run build`，然后运行 `bin/agentrt serve`。浏览器打开 [Web Chat](http://127.0.0.1:8100/)，使用 `.agentrt/local.env` 中的用户令牌。按[重启实验](../docs/zh/quick-start.md)验证待审批任务。

| 方式 | 进程由谁管理 | 用途 |
| --- | --- | --- |
| `embedded` | App Server 加载 TypeScript 或 Pi | 单个 Node.js 进程中通过内存通知领取任务 |
| `subprocess` | App Server 启动并监管本机 Worker | 运行独立的 Codex 或 Java 进程。Worker 通过 HTTP 认领 |
| `remote` | 用户或部署平台单独启动 Worker | 保留本机服务入口，独立更换执行实例 |

`serve` 使用演示配置。连接实际模型或选择 Harness 时使用 `agentrt server`。模型凭据、运行模式和本地文件授权见[运行指南](../docs/zh/runtime/app-server.md)。启用 Codex 前检查本机程序和原生会话存储。

## 需要保留什么

`AGENTRT_APP_HOME` 指向服务数据目录，默认是启动目录下的 `.agentrt`。`AGENTRT_HOME` 是 CLI 与 ACP 的登录配置目录。重启时复用服务数据目录，客户端重新登录原地址即可。切换地址不会自动迁移会话。

[main.ts](src/main.ts) 处理本机配置和演示依赖，[app.ts](src/app.ts) 负责启动与停止各组件。共享服务部署见[独立 Runtime](../deploy/runtime/README.md)。
