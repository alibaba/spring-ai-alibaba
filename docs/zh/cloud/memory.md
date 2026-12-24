---
title: "跨会话记忆"
description: "维护个人偏好、管理记忆库挂载、处理版本冲突与删除范围。"
---

# 跨会话记忆

要让新的对话记住长期偏好，把信息放在 Agent 可访问的记忆库中。要恢复当前任务的进度，请打开[原会话](../runtime/sessions.md)。记忆、工作区和执行记录各有用途。

## 设置个人偏好

个人默认库的 `profile.md` 由用户维护，最多 8192 字节。新建会话时加载一次。先检查是否存在，再决定新建还是更新。

```bash
agentrt stores
agentrt memory list
printf '%s\n' 'Keep API names unchanged.' > profile.md
agentrt memory put profile.md ./profile.md 0
agentrt memory get profile.md
agentrt memory versions profile.md
```

`0` 表示仅新建。编辑时把上次读取的 `headVersion` 作为最后一个参数。版本冲突说明其他端已经写入，请重新读取、合并内容再保存。创建两个会话验证变更时，先后打开旧会话和新会话观察各自的上下文。

## 挂载其他记忆库

```bash
agentrt memory create-store references
agentrt memory bind "$STORE_ID"
agentrt --store "$STORE_ID" memory list
agentrt memory unbind "$STORE_ID" --yes
```

绑定影响新会话。Agent 能否按需读写其他文档取决于挂载和当时的工具权限。平台不会自动将每条对话写入长期记忆。个人默认库仅供本人直接使用个人 Agent 的会话，普通共享会话不加载它。

解除挂载保留库中的文档。`memory delete PATH --version N --yes` 删除文档和版本历史，已进入历史消息、模型上下文或工具回执的副本仍可能存在。
