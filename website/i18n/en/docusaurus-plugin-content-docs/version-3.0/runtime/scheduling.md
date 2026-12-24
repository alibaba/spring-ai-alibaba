---
title: "Scheduling, waits and worker takeover"
description: "Follow a Turn through queueing, claims, lease renewal, suspension and recovery."
---

# Scheduling, waits and worker takeover

Runtime stores the task and its next step. A worker executes that step. One Turn can span several claims. Its identity, committed progress and wait conditions survive the worker process.

An in-process wake, an HTTP long poll or RocketMQ can notify a Worker. Eligibility and the current lease determine whether a free instance can take over. See [task dispatch and Worker claims](dispatch.md).

## Who can advance this Turn?

| Stage | Runtime | Worker |
| --- | --- | --- |
| Accepted | Queue within a thread. Independent threads can run concurrently | Claim when capacity is available |
| Claimed | Match tenant, harness, state version, model route and grants. Issue a time-limited lease | Load the original input and checkpoint |
| Executing | Check the lease and state revision before accepting commits | Renew the lease and save prepared inputs and complete results |
| Waiting for approval, a tool, signal or timer | Store the wake condition | Release execution resources after committing the wait |
| Ready to resume | Make the next step runnable | A compatible instance claims the same Turn |

Without a compatible instance, accepted tasks stay queued. App Server can start a local worker. In production, the deployment system starts and scales worker processes.

## What if the original worker reconnects?

A lease has an `epoch` and task state has a `revision`. A takeover invalidates the previous epoch. Runtime rejects stale commits to protect newer progress. External requests already sent may still complete. [Check write outcomes](recovery.md) by the original execution ID.

## How does the worker find the next step?

For incomplete inference, retry with saved inputs within the remaining budget. If the model already committed tool decisions, inspect each call. Reuse confirmed results and continue waiting for running jobs. Once results arrive, the adapter restores them to the context by call ID and resumes inference.

Adding workers cannot renew an expired grant, satisfy a business condition or resolve an uncertain write. Use [troubleshooting](troubleshooting.md) to identify the blocker.
