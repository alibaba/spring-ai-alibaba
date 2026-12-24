---
title: "Task dispatch and Worker claims"
sidebar_label: "Dispatch and claims"
description: "Choose in-process scheduling, HTTP long polling or RocketMQ and understand notifications, leases and tool receipts."
---

# Task dispatch and Worker claims

Several instances can work on a Turn over its lifetime. Runtime decides which instance can advance it. **A notification signals available work. A successful claim grants authority to execute.** All transports use `agentrt.v1` to recover committed state and submit results with the current claim credentials.

## Choose a notification mechanism

| Deployment | How Workers find work | Typical use |
| --- | --- | --- |
| Embedded [App Server](app-server.md) Worker | In-process wake after commit | Local development, debugging and recovery |
| [Standalone Runtime](deployment.md) and external Workers | An HTTP long poll to the execution endpoint returns as soon as work is available | Custom frameworks, separate networks and outbound-only execution environments |
| [Cloud Agents](../cloud/deployment.md) | Pi and Hands subscribe directly to RocketMQ and claim or inspect the identified work | Multiple replicas, targeted controls and isolated tools |

Process placement and notification transport are separate choices. App Server can also manage a subprocess or accept an external Worker. Workers outside the Runtime process need a reachable execution endpoint and appropriate credentials.

## Dispatch in Cloud Agents

![Runtime publishes work to Pi and Hands over RocketMQ](/img/docs-3.0/dispatch.svg)

Runtime records pending dispatches in the transaction that saves work. Execution replicas claim records, publish outside the transaction and update the records after broker acknowledgement. A failure during publication can result in duplicate delivery. Runtime checks the target by `dispatchId` and verifies version, capacity and eligibility at claim time. A stale notification cannot claim an unrelated Turn.

| Route | Consumer | Confirmation |
| --- | --- | --- |
| `turn-ready` shared Topic | Pi replicas with free slots compete for work | The successful claim returns a lease |
| `turn-owner` LiteTopic | The current Pi instance receives controls by instance ID | It checks the lease epoch and confirms receipt. Session events report the outcome |
| `hands-commands` and `hands-controls` | Hands processes commands and cancellation by execution ID | It checks existing records and revalidates authorization before starting |
| `hands-updates` | Runtime receives progress and results | It checks execution, attempt and receipt IDs and wakes the original Turn |

Policy, configuration and session index changes use separate channels. Applications observe results through the session API and [event streams](subscriptions.md). Clients need no broker connection.

## Locate a stalled task

- **Accepted and queued.** Check compatible Worker heartbeats, free capacity, drain status and pending dispatches. The execution database retains unpublished work during a broker outage for redelivery after recovery.
- **Claimed before an instance exited.** Once the lease expires, a compatible replica can reclaim work from the checkpoint. Late commits must pass run ID, lease epoch and revision checks. See [takeover rules](scheduling.md).
- **Tool started with no final receipt.** Hands can release the current claim and report completion under the same execution ID. After 30 seconds without completion, Runtime schedules a status check. Follow the [recovery rules](recovery.md) for uncertain side effects.
- **Cancellation sent while work still appears active.** `turn.control_received` confirms delivery to the Worker. Watch for a terminal state and check whether the external operation stopped.

Use separate Topic prefixes for each environment. See [Cloud Agents operations](../cloud/operations.md) for dispatch backlog, Worker heartbeats and tool verification.
