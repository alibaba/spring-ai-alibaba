# Tool Connectors

当远程服务已经能够提交和查询作业时，[JobConnector](src/index.ts) 可以在 Runtime 进程中连接它。实际业务操作在远程系统执行，这条路径无需再部署独立 Hands。

![工具执行位置](../../docs/assets/tools-zh.svg)

在服务配置的 `connectors` 中声明 `tenant`、`target` 和 `url`。工具绑定必须指向一致的目标。按需用 `authEnv` 指定凭据环境变量名，MCP 场景显式映射 `start`、`query`、`cancel`。可参考[本地配置生成器](../../tools/runtime/config.mjs)。

1. 认领后使用原执行标识提交作业，记录返回句柄。
2. 作业仍在运行时保留等待条件。原 Agent Worker 可以释放执行资源。
3. 收到结果或恢复后按原执行号与句柄核实，结果交回同一 Turn。无法查证的写入需要人工核实。

工具只能在内网、沙箱或用户设备执行时，改用[独立 Hands](../../workers/hands/README.md) 或[设备绑定](../../docs/zh/cloud/devices.md)。
