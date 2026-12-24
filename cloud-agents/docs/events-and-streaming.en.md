# Durable Session events and public state

Join an existing session with `session.watch({ fromSnapshot: true })`. The client receives a snapshot followed by committed events from its cursor. Use model previews for live display only. Other authorized clients can follow the same session.

![Subscriptions and resumption across replicas](../../docs/assets/subscriptions.svg)

## Listing sessions and restoring on demand

Use `GET /v1/sessions?summary=true&limit=100` to list visible session summaries. Agent Service skips loading a Runtime snapshot for every row. Pass `nextCursor` as `after` for the following page. Always check this cursor because permission filtering can return fewer than 100 items.

Open a session with `GET /v1/sessions/{id}?windowSize=40` for recent work, unfinished turns and authorized approval details. Subscribe to `GET /v1/sessions/{id}/events/stream` with the snapshot's `cursor`. Current access permissions apply on each read. The SDK handles reconnection and expired cursors as described in [Streaming and reconnecting](../../docs/en/sdk/events.md).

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
