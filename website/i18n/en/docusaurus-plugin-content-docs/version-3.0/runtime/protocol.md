---
title: "Runtime API and worker protocols"
sidebar_label: "Runtime API and worker protocol"
description: "Identify the endpoints, credentials and recovery keys used by clients, agent workers and tool executors."
---

# Runtime API and worker protocols

Use this reference for direct connections to a standalone runtime. Applications on Cloud Agents use the [platform session API](../cloud/api.md) through Gateway. Use the [client SDKs](../sdk/reference.md) to share client code across both deployments.

## Session API

Direct calls use a bearer user token. In an existing session, submit text and look up the receipt by request ID. Set `SESSION_ID` to the current session ID and `AGENTRT_URL` to the App Server or Runtime session endpoint.

```bash
session_call() {
  curl --fail-with-body "$AGENTRT_URL/v1/session/$1" \
    -H "Authorization: Bearer $AGENTRT_TOKEN" \
    -H "Content-Type: application/json" --data "$2"
}
session_call submit "{\"version\":\"agentrt.v1\",\"data\":{\"sessionId\":\"$SESSION_ID\",\"requestId\":\"check-01\",\"input\":\"Hello\"}}"
session_call receipt "{\"version\":\"agentrt.v1\",\"data\":{\"sessionId\":\"$SESSION_ID\",\"requestId\":\"check-01\"}}"
```

Generate a new `requestId` for each new request. Retain the identifier and input when retrying. `POST /v1/session/snapshot` reads the view and `GET /v1/session/watch` streams SSE events. Subscription parameters include `sessionId` and optional `threadId`, `cursor` and `preview`. `POST /v1/session/control` takes a separate request ID for the operation, the target `turnId` and an `action`.

## Agent workers and tool executors

The following paths use POST under `/v1/`. Give execution credentials only to the corresponding trusted processes.

| Caller | Paths | Identifiers to keep |
| --- | --- | --- |
| Agent worker | `worker/claim` | Declare `harness` and `stateVersion`. Receive the task, lease epoch and revision |
| Agent worker | `worker/renew`, `worker/commit` | Session, Thread, Turn, `runId`, `epoch` and `revision`. Commits also carry `commitId` and `kind` |
| Hands | `execution/claim`, `execution/renew`, `execution/observe` | Track `executionId` and `iteration`. Report status and `receiptId` |
| Asynchronous tool callback | `execution/complete` | Original execution ID, job `handle`, status and `receiptId` |

Framework developers can use a [Harness Adapter](adapter.md) to claim and commit. When implementing another language, use `runtime/protocol/openapi.json` from the deployed revision. See the [protocol definition](https://github.com/alibaba/spring-ai-alibaba/blob/feat/durable-runtime-standalone/runtime/protocol/openapi.json).

## Resumption, presence and diagnostics

| Path | Caller | Purpose |
| --- | --- | --- |
| `session/snapshot` and `session/history` | Client | Set `windowSize` on the snapshot. Use `historyCursor` for older messages and `cursor` for new events |
| `worker/presence` and `execution/presence` | Agent Worker and Hands | Register an instance and capacity. Presence heartbeats and task leases are independent |
| `worker/confirmSignal` | Current Agent Worker | Confirm delivery of a targeted control. Clients observe its effect through events |
| `admin/diagnostics` | Authorized operator | Inspect wait reasons, the assigned replica and model attempts by session and Turn |

Use the `POST /v1/` prefix for these paths. See [resuming SSE](subscriptions.md) and [claiming work](dispatch.md).
