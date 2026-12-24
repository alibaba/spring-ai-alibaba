---
title: "Session HTTP API"
description: "Create sessions, submit Turns, check receipts, control execution and resume SSE through Gateway."
---

# Session HTTP API

Use a platform-issued token and the tenant and namespace that own the resource. These Bash snippets assume an [available agent version](agents.md). The cloud API identifies a Turn with `runId`.

## Create and submit

```bash
BASE_URL=http://127.0.0.1:18080
headers=(
  -H "Authorization: Bearer $TOKEN"
  -H "X-Managed-Agents-Tenant: $TENANT"
  -H "X-Managed-Agents-Namespace: $NAMESPACE"
  -H 'Content-Type: application/json'
)
curl --fail-with-body "$BASE_URL/v1/sessions" "${headers[@]}" \
  -H 'Idempotency-Key: create-001' --data "{\"agent\":\"$AGENT_ID\"}"
```

Set `SESSION_ID` to the response’s `id`. Creation and submission use separate idempotency keys. Use each example key only for that operation and its retries.

```bash
SESSION_URL="$BASE_URL/v1/sessions/$SESSION_ID"
curl --fail-with-body "$SESSION_URL/requests" "${headers[@]}" \
  -H 'Idempotency-Key: task-001' \
  --data '{"operation":"submit","payload":{"input":"Hello"}}'
curl --fail-with-body "$SESSION_URL" "${headers[@]}"
```

The returned `requestId` and `runId` indicate acceptance. Query `receipt` after a response loss. Reuse the key and original content if retrying.

## Control the same task

Send `operation` and `payload` to `POST /v1/sessions/{id}/requests`. Assign a fresh `Idempotency-Key` to each distinct write.

| `operation` | `payload` | Purpose |
| --- | --- | --- |
| `receipt` | `requestId` | Look up acceptance |
| `run` / `interactions` | `runId` | Inspect state or pending items |
| `steer` | `runId`, `input` | Guide ongoing work |
| `respond` | `runId`, `interactionId`, `response` | Send a boolean for approval or agreed JSON for manual tools |
| `cancel` | `runId` | Request cancellation and verify final state |

## Load the list and initial view

Reuse the URLs and headers above. Fetch summaries for the list and a windowed snapshot only when a session opens.

```bash
curl --fail-with-body "$BASE_URL/v1/sessions?summary=true&limit=100" "${headers[@]}"
curl --fail-with-body "$SESSION_URL?windowSize=40" "${headers[@]}"
```

Pass the list’s `nextCursor` as `after`. Permission filtering can produce short pages, so check the cursor before stopping. The snapshot’s `cursor` is the starting position for the event stream below.

## Subscribe and resume

Set `CURSOR` to `snapshot.cursor` from the snapshot or the last processed SSE event ID. Omit `Last-Event-ID` for an initial subscription from the beginning.

```bash
curl -N --fail-with-body "$SESSION_URL/events/stream" "${headers[@]}" \
  -H "Last-Event-ID: $CURSOR"
```

For pages use `GET /v1/sessions/{id}/events?cursor=...&limit=100`. Keep `sequence` as a decimal string and `cursor` unchanged. Events, message history and session lists have distinct cursors. See [event streaming](../sdk/events.md) and the [platform API reference](https://github.com/alibaba/spring-ai-alibaba/blob/feat/durable-runtime-standalone/cloud-agents/docs/api-reference.md).
