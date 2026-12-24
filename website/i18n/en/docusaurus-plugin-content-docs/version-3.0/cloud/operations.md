---
title: "Verify and upgrade hosted execution"
description: "Validate Pi configuration, test a model and tool round trip, drain work and roll back a deployment."
---

# Verify and upgrade hosted execution

After startup, check that workers can claim platform tasks. Then verify that a real model can select a tool and consume its result. Run these commands in the repository root used in the [deployment guide](deployment.md).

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
