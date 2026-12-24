# RocketMQ delivery for Cloud Agents

Cloud Agents uses a shared NORMAL Topic for runnable Turns and LiteTopics for instance control and remote tools. The Runtime dispatches work internally. Both the Runtime and Pi connect directly through the RocketMQ Node.js SDK. Hands uses the Java SDK. External Workers can use HTTP long polling and embedded App Server Workers use in-process notifications. All three use `agentrt.v1`.

![Task dispatch and tool receipts](../../docs/assets/dispatch.svg)

| Topic suffix | Consumer group suffix | Delivery |
| --- | --- | --- |
| `turn-ready` | `turn-ready-runner` | Pi requests one delivery per free slot. The Runtime checks the dispatch ID before granting a lease. |
| `turn-owner` | `turn-owner` | The current instance subscribes to its own ID. On a signal it checks the lease and pending controls. |
| `hands-commands` | `hands-worker` | Hands claims the specified execution, checks its durable ledger and verifies permission before starting a tool. |
| `hands-controls` | `hands-worker-controls` | Cancellation uses a separate subscription and the same execution ID. |
| `hands-updates` | `hands-brain` | The Runtime validates and stores the observation using the execution ID, attempt and receipt ID. |
| `platform-changes` and `session-changes` | `platform-projection` and `session-index` | Platform permissions, configuration and session indexing use separate streams. |

Provisioning also reserves `turn-signal` for other schedulers. The standalone Runtime uses `turn-owner` for directed signals. Hands uses shared wildcard groups with the execution ID as the LiteTopic. Control and result messages may arrive out of order. The Runtime checks the attempt under the session lock.

Pi generates a fresh instance ID at startup, waits for the initial full subscription sync, subscribes to its `turn-owner` subtopic and only then claims Turns. Workers validate the session, Turn, run ID and lease epoch before acting on an owner signal. Build the images from the pnpm workspace to include the [Node SDK 1.1.2 subscription ordering patch](../../patches/rocketmq-client-nodejs@1.1.2.patch). This prevents an empty startup sync from overwriting the instance subscription.

## Delivery and recovery

The Runtime commits an outbox entry with the task. Execution replicas lease due entries, publish outside the transaction and confirm each receipt after broker acceptance. A missing claim causes redelivery. A successful claim replaces the alarm with the lease deadline. Retrying an expired dispatch cannot take another Turn. A Worker that dies after a tool starts can be replaced without losing the execution ID. An uncertain outcome requires reconciliation.

Only IDs and routing metadata travel on the command Topics. Hands encrypts observations using AES-GCM before sending. Observations larger than 1 MiB use the authenticated execution API directly. Model prompts and tool arguments are fetched after authorization. During an MQ outage, pending deliveries stay in the database. The managed workers do not switch to broad HTTP claims.

## Long-running tools and flow control

Hands reports a running operation using `executionId` as its handle and releases the claim. The Hands ledger keeps terminal events pending until publication succeeds. A replacement using the same store can republish them. The Runtime resumes the original Turn on completion. If a receipt is missing after 30 seconds, it checks the same execution ID. A completion can precede the running receipt. The Runtime only accepts an authorized outcome for that execution and keeps uncertain effects pending reconciliation.

`AGENTRT_DISPATCH_CONCURRENCY` limits in-flight sends per Runtime replica to 16 by default (1–128). Controls have priority and batches reserve space for ordinary work. Unclaimed work backs off after broker acceptance. A `turn-owner` signal remains pending until Pi verifies the run and lease epoch and reports `worker/confirmSignal`, or the lease expires. `turn.control_received` confirms delivery. Check session events for the outcome of pause, cancel or steer.

Pi and Hands register every 5 seconds. After 15 seconds of silence the instance cannot claim new work. Capacity counts valid leases. Draining and heartbeat expiry preserve current leases. Pi must match the pinned Harness and state versions. See [runtime operations](../../docs/en/cloud/operations.md).

## Provisioning

All components share the same proxy endpoint and namespace, default `managed`. Use a distinct namespace for each deployment. See [deployment settings](../deploy/README.en.md#cloud-dispatch).

Self-managed RocketMQ requires a LiteTopic-capable Broker and Cluster Proxy. Set `ROCKETMQ_HOME`, `MANAGED_MQ_NAMESRV` and `MANAGED_MQ_CLUSTER`, then run [managed-mq-init.sh](../deploy/managed-mq-init.sh). Enable `enableProxyAutoRenew` on the Proxy. The proxy minimum long-poll timeout and reserve must fit the scheduler's configured receive wait. For a dedicated local proxy, use 100 milliseconds for each. Omit `lite.sub.wildcard` on the explicit owner subscription group. RocketMQ 5.5.1 enables wildcard subscription when the attribute key is present.

For Alibaba Cloud RocketMQ, use an instance that supports LiteTopic clustering consumption. The [cloud provisioning script](../deploy/managed-cloud-mq-init.py) provisions the NORMAL Turn dispatch Topic and five LITE parent Topics. Turn dispatch uses SimpleConsumer. The LiteTopic groups use `CLUSTERING` for shared delivery and `LITE_SELECTIVE` for owner signals. Verify shared and owner delivery on the instance before deploying.

[Alibaba Cloud LiteTopic](https://www.alibabacloud.com/help/en/apsaramq-for-rocketmq/cloud-message-queue-rocketmq-5-x-series/developer-reference/litetopic)
