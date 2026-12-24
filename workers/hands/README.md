# 独立 Hands Worker

需要在用户设备或特定网络中运行工具时，部署这个 TypeScript 执行器。它使用 [Hands SDK](../../sdk/hands/README.md) 连接执行接口。托管平台的 Java 执行器见 [Tool Worker](../../cloud-agents/tool-worker/README.md)。

## 运行条件

[启动入口](src/index.ts) 从 `AGENTRT_HANDS_CONFIG` 读取 JSON，默认使用 `.agentrt/hands.json`。在 Runtime 中先登记匹配的目标和工具绑定。

| 配置 | 含义 |
| --- | --- |
| `endpoint`、`tokenFile` | Runtime 地址与专用凭据。也可提供 `AGENTRT_HANDS_TOKEN` |
| `workspace`、`root` | 工作区标识及已存在的本机目录 |
| `state` | 独立的持久目录，保存 `executions.db`。放在工作区之外 |
| `subjects`、`manifest` | 允许的主体和执行环境声明 |
| `tools` | 允许的工具名、类型和审批要求。内置文件、目录、沙箱和 MCP 实现见 [plugins.ts](src/plugins.ts) |

从根目录构建后执行 `node workers/hands/dist/index.js`。执行器向外发起连接。重启时保留状态目录与原工作区。工具效果不明时先按原执行号核实，重新启动 Worker 不能证明先前的操作失败。

[工具环境选择](../../docs/zh/runtime/tools.md) · [平台设备配对](../../docs/zh/cloud/devices.md) · [English](../../docs/en/runtime/tools.md)
