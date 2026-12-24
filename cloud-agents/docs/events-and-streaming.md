# Durable Session 事件和公开状态

客户端通过 `session.watch({ fromSnapshot: true })` 加入已有会话，先读快照，再按游标接收已提交的事件。模型预览只用于即时展示。具有访问权限的其他终端可以从同一会话继续观察。

## 跟踪工具执行

通过 `executionId` 关联审批、执行进度与最终结果。模型返回的 `callId` 只在当前步骤中标识调用。不同步骤可以使用相同的 `callId`。

会话快照的 `tools` 和任务详情的 `operations` 都可以携带 `toolRecovery`。正常执行和终态无需这个字段。

| 状态 | 客户端如何处理 |
| --- | --- |
| `checking` | 暂时无法查询原作业。Runtime 继续查证，`failures` 是连续失败次数 |
| `retrying` | 已声明幂等的本地工具等待重试，执行编号保持不变 |
| `workspace_unavailable` | 等待原绑定的工作区和工具重新可用 |
| `verification_required` | 工具可能已执行。先由工具提供方或获授权的运维人员核对原始记录，避免重复执行 |

## 订阅公开进度

```ts
for await (const { version, value } of session.watchState("main", { signal })) {
  renderProgress(value, version);
}
```

应用通过 `ctx.publish` 显式发布公开字段。SDK 按 Thread 加载快照，按版本应用 `state.patch`，遇到版本缺口时重新获取授权快照。会话检查点的私有业务状态和模型输入保持隔离。CLI 通过 `agentrt state [THREAD] -f` 订阅，ACP 通过 `_managed/state` 读取当前版本。会话恢复会提交新的公开版本，分支独立维护自己的进度。

[API 参考](api-reference.md)
