# 工作区与文件工具

`@agentrt/workspace` · [框架选型](../README.md) · [接入指南](../../docs/zh/runtime/tools.md) · [English](../../docs/en/runtime/tools.md)

[工作区实现](src/index.ts) 为已授权的项目目录提供文件和命令工具。调用方传入工作区路径，由执行工具的进程访问本地文件。

仅绑定允许 Agent 操作的目录。执行器更换实例时，需要重新挂载原目录，或根据记录的版本恢复文件。Runtime 保存任务进度和工具结果，文件生命周期由工作区管理。需要独立隔离或内网访问时，使用 [Hands](../../workers/hands/README.md)。
