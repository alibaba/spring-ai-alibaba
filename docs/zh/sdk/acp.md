---
title: "编辑器接入 ACP"
description: "配置 stdio 入口，加载已有会话，从编辑器发送消息和回应审批。"
---

# 编辑器接入 ACP

ACP（Agent Client Protocol）适配器是编辑器与 Agent SDK 之间的本地进程。编辑器用 stdio 发送 JSON-RPC 请求，适配器使用 CLI 的连接配置访问 App Server 或 Cloud Agents。关闭编辑器后，仍可通过另一个客户端找回已提交的工作。

## 配置进程

先按 [CLI 指南](cli.md) 登录并确认 `agentrt list` 可用。在支持 ACP 的编辑器里填写下列启动参数。各编辑器保存配置的外层字段可能不同。替换示例路径，并确保编辑器可以找到 Node.js。

```json
{
  "command": "/absolute/path/to/agent-runtime/bin/agentrt-acp",
  "env": {
    "AGENTRT_HOME": "/absolute/path/to/client-profile",
    "AGENTRT_AGENT": "review"
  }
}
```

`AGENTRT_HOME` 必须指向刚才已登录的目录。`review` 是本地演示 Agent。托管模式下将 `AGENTRT_AGENT` 设成自己的 Agent ID，或移除此项让平台解析个人 Agent。需要本机目录时，先[配对设备](../cloud/devices.md)，在新建托管会话前设置 `AGENTRT_DEVICE`。

## 验证接入

- 初始化时协商协议版本 1。通过 `session/list` 找到历史会话，用 `session/load` 加载。另起对话才调用 `session/new`。
- `session/prompt` 提交文本，`session/update` 返回增量。审批通过 `session/request_permission` 请求用户决定。只有明确停止当前任务时才发送 `session/cancel`。
- 在 CLI 中查看相同 ID 的会话。如果列表不同，核对登录账号、空间、`AGENTRT_HOME` 和编辑器继承的环境变量。加载会话不会将编辑器目录上传到平台。

## 在编辑器内操作已有任务

支持斜杠命令的编辑器可以直接使用下面的命令。请用实际 ID 替换占位符。

```text
/status
/watch TURN_ID
/steer TURN_ID Include tests
/cancel-turn TURN_ID
```

这些命令按需选择。`/watch` 只跟踪，`/steer` 追加要求。只有确定要终止任务时才用 `/cancel-turn`。

有权限的个人会话可以用 `/placement` 查看当前执行位置。`/placement harness=cloud read_file=DEVICE_ID` 预览云端推理和设备读取的组合。检查目标与模型地址后，在一分钟内使用返回的 `/confirm-placement` 命令确认。超时或目标变化时重新预览。
