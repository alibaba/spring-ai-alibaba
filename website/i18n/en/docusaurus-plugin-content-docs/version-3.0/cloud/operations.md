---
title: "Verify and upgrade hosted execution"
description: "Validate Pi configuration, test a model and tool round trip, drain work and roll back a deployment."
---

# Verify and upgrade hosted execution

After startup, check that workers can claim platform tasks. Then verify that a real model can select a tool and consume its result. Run these commands in the repository root used in the [deployment guide](deployment.md).

[Dispatch and targeted controls](../runtime/dispatch.md) · [Subscriptions and slow clients](../runtime/subscriptions.md)

## Check configuration and execution

```bash
tools/managed-native.sh check-pi-config
```

The local Compose check summarizes tenant access, Pi configuration, replicas, model routes and Hands targets. Keep the full rendered configuration private because it contains credentials. For queued tasks, compare the agent definition with the worker's permissions and startup configuration.

| Check | Action | Expected result |
| --- | --- | --- |
| Admission and recovery | Build development images and run `tools/managed-native.sh test-pi` | Two isolated Pi replicas can hand off a task. The approved tool result returns to that task |
| Deployed model and tools | Run the read-only probe below | The model requests a tool, receives the result and returns the expected marker in a second model step |
| Client access | Submit through Gateway as a regular user and retrieve the receipt from a second client | Both clients see the same Turn ID. Unauthorized users cannot read the result |

Give a dedicated probe agent only `read_resource`. Publish a skill named `review` with a unique, non-sensitive marker on its last line. Set `AGENTRT_URL` to Gateway, `AGENTRT_TOKEN` to a user token, `AGENTRT_PROBE_AGENT` to the agent ID and `AGENTRT_PROBE_MARKER` to the marker. Set `AGENTRT_TENANT` and `AGENTRT_NAMESPACE` for other spaces.

```bash
tools/managed-native.sh check-pi
```

This release check incurs model charges. It archives the probe session on success. Use ordinary health endpoints for container liveness.

## Inspect execution and drain a single Worker

Open `/ops` on the private Runtime endpoint. The default Compose address is `http://runtime:8100/ops` inside the network. Compose does not publish this port by default. In a split deployment, connect to the execution service. Enter a tenant admin token to check online instances, free slots, due deliveries and model retries. Enter a session ID and Turn ID to inspect waits, handoffs, tool receipts and the final state. Fleet and backlog data refresh every 10 seconds. The timeline loads on demand.

For self-hosted deployments, supply a separate `AGENTRT_ADMIN_TOKEN` of at least 32 characters to all Runtime replicas in `runtime.yaml`. It is unset by default. The credential can modify tasks and Workers. Use a secret manager and private TLS access. Keep it out of end-user clients. The Gateway does not route these endpoints.

| Management endpoint | Usage |
| --- | --- |
| `GET /metrics` | Returns JSON by default. Request `Accept: text/plain` for Prometheus. Read shared database gauges once per tenant. Sum rates of per-process counters across replicas. Counters reset on restart. |
| `POST /v1/admin/workers` | List instance IDs, identities, versions, capacity, busy slots, heartbeats and drain status. |
| `POST /v1/admin/drain` | Send `subject`, `instanceId` and `enabled: true` to stop new claims on that instance. Existing leases can still commit. Wait for `busy` to reach zero and check external tools before replacing the instance. Set `enabled` to `false` to resume claims. |
| `POST /v1/admin/diagnostics` | Send `sessionId` and `turnId`. Pass `next` as `after` to read the next 100 events. Inspect trace ID, wait reason, execution IDs, claiming instances, model attempts and usage. Message bodies, model inputs and tool arguments are excluded. |

Use `Authorization: Bearer <token>`. POST requests take `Content-Type: application/json` and the envelope `{"version":"agentrt.v1","data":{}}`. Put arguments in `data`. Other compatible Workers remain available while an instance drains. To stop admission for the entire service, use the deployment setting below.

Set `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` to a private OTLP HTTP endpoint including `/v1/traces`. The Runtime asynchronously exports business spans from dispatches and committed events. Gateway forwards or generates `traceparent` on submission. The Turn keeps its trace ID when another Worker takes over. Unsampled requests are excluded. Export failures do not block execution. Monitor `agentrt_trace_dropped_total` for lost spans.

## Pause admission and drain outstanding work

Back up the execution database and workspaces. Record the current images, configuration, state formats and outstanding tasks. These commands pause new work in the selected environment. Rehearse in isolation first.

```bash
MANAGED_AGENTS_RUNTIME_ADMISSION=drain tools/managed-native.sh up -d --wait --no-deps agent-service
tools/managed-native.sh drain-status --local
```

Once all Agent Service replicas load the setting, new sessions and new Turns should return HTTP 503. Existing requests still support queries, approvals and receipt lookup with the original request ID. **Keep the old workers** until their versions have no more work to claim.

- Check `active_turns`, `approvals`, `in_flight_tools` and `unknown_results` by tenant and definition version. All four should be zero for affected versions. [Verify external writes](../runtime/recovery.md) with unknown outcomes.
- Check separately for requests accepted by Agent Service but still awaiting delivery to Runtime. Historical sessions can remain. Include the current version in rollback checks.
- For external PostgreSQL, configure read-only access to the execution database and run `tools/managed-native.sh drain-status`. With Helm, `managedAdmission` controls admission and `piWorker.replicas` sets the number of identical replicas.

## Resume or roll back

Upgrade Runtime first, then Agent Service and the matching workers. Check that the new version reads existing state before resuming admission.

```bash
MANAGED_AGENTS_RUNTIME_ADMISSION=active tools/managed-native.sh up -d --wait --no-deps agent-service
```

If validation fails, keep admission paused, restore compatible images and settings, and recheck outstanding work. If newer checkpoints are unreadable by the old version, retain compatible workers to complete those tasks. Never relabel a checkpoint to force takeover by a different harness.

### Diagnose session lag

On Runtime replicas serving both sessions and execution, compare the increases in `session_readers_total` and `session_page_reads_total` from `/metrics` over the same interval. Their ratio estimates logical reads served per page. Each page can require additional authorization and state queries. The ratio does not measure SQL statement counts.

When `session_slow_disconnects_total` rises, check client processing speed and proxy buffering. Reconnect from the last processed event cursor. A rise in `session_preview_dropped_total` indicates skipped live previews. Committed events remain available for catch-up within retention. For encrypted live previews across replicas, configure the same `AGENTRT_PREVIEW_KEY` of at least 32 characters on each replica.
