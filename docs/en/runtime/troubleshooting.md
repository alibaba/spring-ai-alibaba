---
title: "Troubleshoot a stalled task"
description: "Use task state to distinguish connection issues, worker mismatches, pending approvals and uncertain outcomes."
---

# Troubleshoot a stalled task

Keep the `sessionId`, `requestId`, `turnId` and the last committed cursor. Avoid creating a second task while diagnosing the first. These commands assume the [quickstart](../quick-start.md) CLI setup.

```bash
agentrt --session "$SESSION_ID" status
agentrt --session "$SESSION_ID" receipt "$REQUEST_ID"
agentrt --session "$SESSION_ID" turn "$TURN_ID"
```

| Symptom | Check first | Next step |
| --- | --- | --- |
| Terminal disconnected after submission | Original receipt | Reattach if found. Retain the key and payload for a retry |
| Queue never advances | Earlier tasks, capacity, harness and state version | Resolve earlier waits or start a matching worker |
| Task waiting | Approval, device, timer or receipt | Find the existing interaction or execution ID |
| Reconnected device remains idle | Device binding, directory, receipts and permissions | Restore the directory and reconcile uncertain writes |
| Event gap or invalid cursor | Cursor's session and read permission | Clear previews, reload a snapshot and continue from its cursor |
| Session missing after restart | Service URL, tenant, identity and store | Check `AGENTRT_HOME`, `AGENTRT_APP_HOME` or the database connection |

## When to involve an operator

`program_changed` indicates incompatible execution code. `program_history_invalid` indicates missing or invalid history. Restore a matching program in the first case and investigate the durable records in the second. If an external system cannot confirm an effect, reconcile with its owner before acting on the original operation.

For hosted sessions also check [control-plane dependencies](../cloud/deployment.md). Remove credentials, private messages and sensitive arguments from diagnostics.
