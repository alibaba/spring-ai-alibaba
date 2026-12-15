# Managed Agents Python SDK

Python 3.9+; install the wheel from the same release as the server, or `pip install -e '.[dev]'` here.

## Java Durable Sessions

```python
from managed_agents import ServiceClient

managed = ServiceClient(base_url, api_key=api_key, tenant=tenant, namespace=namespace).managed_sessions()
session = managed.create_session({"agent": {"id": agent_id, "version": 1}, "environmentId": environment_id}, idempotency_key="create-001")
run = managed.submit(session["id"], "Review the project", idempotency_key="run-001")
snapshot = managed.snapshot(session["id"])
for event in managed.stream(session["id"], cursor=snapshot["cursor"]):
    # Apply successfully, then save event["cursor"]. Filter event["runId"] for one Run.
    pass
```

Mutations use `/v1/sessions/{id}/requests` with an operation, payload and stable idempotency key.
Retry an uncertain response with the same key/body. `run`, `steer`, `inject`, `respond`, `cancel`, `resume`, `restore`, `fork`,
`events` and `stream` use Durable identities; `request` exposes other platform operations.
Use `steer`/`inject` only for an active Run and `respond` with the public interaction ID.
Restore requires `expected_position`; restore/fork require settled checkpoints and do not reverse external side effects.
A stream cursor expiry requires a fresh snapshot before reconnecting.
SSE resumes persisted history; disconnection does not cancel work. Sequences are strings.

Files are uploaded through `request(session, "file.put", payload, idempotency_key=...)` with
`{name, mediaType, base64}` (8 MiB decoded maximum). File IDs are not supported as model input.
Artifacts, model-call budgets and lifecycle also use `request`; inspect current capabilities.
See the [API reference](../../../docs/api-reference.en.md) and
[architecture](../../../docs/durable-reconstruction.en.md) for operation payloads and boundaries.

## Platform and external runtimes

The parent `ServiceClient` uses `/api/v1/agent-sessions` for product targets such as Teams,
Workflows and External/Hosted Agents. It is separate from the native Durable client.
`ManagementClient` manages Agents, Applications, Teams, Workflows and credentials.
Platform tokens and Application keys retain the original caller; bootstrap worker credentials
are not user invocation credentials. Read target capabilities before optional actions.

`instrument(..., control_plane_http=base, transport="http")` registers an external worker and
exchanges commands/events through `/api/v1/agent-runtime/exchange`. `transport="grpc"` selects
the Runtime Protocol listener. `start_grpc=False` disables the push transport, not only gRPC.
Use the optional `openclaw` extra for WebSocket integration.

JSON responses are bounded at 16 MiB, SSE events at 1 MiB. HTTP runtime batches target 16 MiB;
individual journal records and gRPC requests have their own package limits. Close streams when
stopping observation. Redirects are rejected to keep caller credentials at their intended host.

## Develop

```sh
python -m pip install -e '.[dev]'
python -m pytest
python -m build
```

Licensed under Apache-2.0; see `LICENSE`.
