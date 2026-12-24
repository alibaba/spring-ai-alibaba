# Runtime 协议客户端 · com.alibaba.agentrt:runtime-sdk

供框架集成和需要直接访问 `agentrt.v1` 的进程使用。通过 Runtime 地址和对应身份提交请求、查询回执、读取快照与事件。执行操作要求匹配的执行凭据。

需要同时连接本地 App Server 和 Cloud Agents 的业务应用，使用[统一 Agent SDK](../README.md)。平台用户凭据交给 Gateway，执行凭据只保存在执行环境。

[直连示例](../../../examples/runtime/Chat.java) · [协议参考](../../../docs/zh/runtime/protocol.md) · [English](../../../docs/en/runtime/protocol.md)
