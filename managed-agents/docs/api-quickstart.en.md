# Session API quickstart

Configure an Agent, environment and model binding through Control Plane, then create a Session with `POST /v1/sessions`. Set `BASE_URL` to the public Gateway address (locally `http://127.0.0.1:18080`). Send platform credentials and scope headers.

Use the published `AGENT_ID` and its `TENANT` and `NAMESPACE`. This request uses the default resource bindings. Keep the same creation key when retrying a lost response. Choose a new key for a different Session.

```sh
curl --fail-with-body "$BASE_URL/v1/sessions" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H "X-Managed-Agents-Tenant: $TENANT" \
  -H "X-Managed-Agents-Namespace: $NAMESPACE" \
  -H 'Idempotency-Key: create-001' \
  --data "{\"agent\":\"$AGENT_ID\"}"
```

Set `SESSION_ID` to the returned `id`. The Session is now ready. Submit the first Turn and subscribe to its events.

```sh
curl --fail-with-body "$BASE_URL/v1/sessions/$SESSION_ID/requests" \
  -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: hello-001' \
  --data '{"operation":"submit","payload":{"input":"Hello"}}'

curl --no-buffer --fail-with-body \
  "$BASE_URL/v1/sessions/$SESSION_ID/events/stream" \
  -H "Authorization: Bearer $TOKEN"
```

`submit` returns `requestId` and `runId` and means admission, not completion. Use `run` to read terminal status and structured output. An SSE frame ID is an opaque cursor; its data is a Durable Event with a decimal string sequence. Native journal positions are not event cursors.

Archive prevents new work. Delete cancels work before Sandbox cleanup and retains ledger evidence. Approval requires a pending interaction; existing receipts may be retried. Restore requires an idle Session and matching definition version; it does not undo external effects. Uploaded files are independently managed resources; automatic file_id injection into user messages is not supported.

[API](api-reference.en.md) · [Architecture](durable-reconstruction.en.md)
