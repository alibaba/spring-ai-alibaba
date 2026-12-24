# Durable Session events and public state

Join an existing session with `session.watch({ fromSnapshot: true })`. The client receives a snapshot followed by committed events from its cursor. Use model previews for live display only. Other authorized clients can follow the same session.

## Tracking a tool execution

Correlate approvals, progress and results by `executionId`. The model’s `callId` identifies a call within one step and may recur in later steps.

Snapshot `tools` and run `operations` can include `toolRecovery`. The field is absent during normal execution and after completion.

| State | What to expect |
| --- | --- |
| `checking` | The original job could not be queried. Runtime retries the lookup. `failures` counts consecutive failed checks |
| `retrying` | A local tool declared idempotent is scheduled to retry with the same execution ID |
| `workspace_unavailable` | Execution awaits the bound workspace and tool set |
| `verification_required` | The effect may have occurred. Ask the provider or an authorized operator to verify the original record before attempting another execution |

## Following public progress

```ts
for await (const { version, value } of session.watchState("main", { signal })) {
  renderProgress(value, version);
}
```

The application explicitly publishes public fields through `ctx.publish`. The SDK loads a per-thread snapshot, applies versioned `state.patch` events and fetches an authorized snapshot again on a version gap. Private application state and model inputs remain isolated. Subscribe with `agentrt state [THREAD] -f` in the CLI or read the current version with `_managed/state` over ACP. Restoring a checkpoint creates a new public version. Forks track their own progress.

[API reference](api-reference.en.md)
