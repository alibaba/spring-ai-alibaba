---
title: "Resume across clients and transfer context"
description: "Share a session, choose execution locations, and review the context you copy between services."
---

# Resume across clients and transfer context

Before changing clients, execution location or service, check where the session is stored. Submit and control requests in the CLI, inspect progress and approvals in Web Chat, or use ACP in an editor. Each client accesses progress stored by the session service.

| Goal | Action | What carries over |
| --- | --- | --- |
| Continue from another client | Sign in to the same service and open the same session | Turn IDs, approvals, committed output and tool results |
| Use local files from the cloud or run inference steps on a device | Run a [personal device](../cloud/devices.md) and review the `placement` change | The cloud retains the session and journal. Changes apply to future Turns |
| Change the endpoint from local to cloud | Run `agentrt connect cloud` or pass `--mode cloud` once | Only the connection changes. Each service owns separate sessions, credentials, cursors and IDs |
| Carry selected history to another service or harness | Export, review and import text | A new session has the source information and selected text |

## Continue the same task

Set up the [CLI](cli.md) or [sign in to the cloud](../cloud/quick-start.md). You can close the observer after submitting.

```bash
agentrt --mode cloud --session "$SESSION_ID" send "Review the notes" --request review-1
agentrt --mode cloud --session "$SESSION_ID" receipt review-1
agentrt --mode cloud --session "$SESSION_ID" watch
```

On another client, use the same identity or an authorized collaborator account to open the original session. Read a snapshot before watching new events. Clients can resume from their own cursors. Reconnecting does not dispatch tools again. In shared sessions, the platform checks the sender and role. Personal device placement requires an eligible private root session.

## Review context before transferring it

Sign in to the source and destination separately. Use the saved connection for each and clear environment overrides that select another endpoint or identity. This example copies completed exchanges from a local session to a cloud Agent.

```bash
agentrt transfer export "$LOCAL_SESSION" --mode local --last 4 --out review.json
agentrt transfer inspect review.json
```

Check the source, questions, answers, summary and text attachments. The file can contain sensitive data. Review what you are willing to share with the destination service and model even if automatic credential checks pass. Narrow the selection and export to a fresh file if needed. Set `DIGEST` to the reviewed `digest` and `CLOUD_AGENT` to the destination Agent ID.

```bash
agentrt transfer import review.json --mode cloud --agent "$CLOUD_AGENT" \
  --confirm "$DIGEST" --request review-import-1
```

Keep the returned destination `sessionId`. The import starts no model or tool activity. Your first new request supplies the imported text as reference context. For network retries reuse the same file, request ID and target Agent.

- A signed-in owner needs an idle private session with an active grant. The destination must be new and empty.
- The default is the last eight successful main-thread Turns. Choose up to 32 with `--last N` or repeated `--turn ID` flags. Alternatively use `--summary-only --summary "..."`. Attach up to 16 text resources via `--text NAME=FILE`. The complete context is limited to 96 KiB.
- Source information and selected text reach the new service. Native threads, checkpoints, in-flight operations, approvals, permissions and credentials do not transfer as execution state.

## Use the API

Connect to the two services separately using the [TypeScript SDK](typescript.md). Present the full preview and submit the digest confirmed by the user.

```ts
const preview = await local.open(localId).exportContext({ limit: 4 });
const approvedDigest = await reviewWithUser(preview);
const imported = await cloud.importSession(preview, {
  agentId: cloudAgentId,
  requestId: "review-import-1",
  confirmedDigest: approvedDigest,
});
```

Your application supplies `reviewWithUser`. Review the context again on a digest mismatch. To change inference or tool locations for an existing cloud session, use `placement()` and `configurePlacement()` as described in the [personal device guide](../cloud/devices.md).
