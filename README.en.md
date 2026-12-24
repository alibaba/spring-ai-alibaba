# Agent Runtime

[中文](README.md) · [Documentation](docs/README.md) · [Quickstart](docs/en/quick-start.md) · [RocketMQ deployment](#rocketmq-deployment-architecture) · [Choose an SDK](docs/en/choose.md)

**Agent Runtime gives agent frameworks and harnesses durable execution.** A request becomes a **Turn** once accepted. Close a browser, restart a worker or wait for human approval. Clients can still find the same Turn, and a compatible worker can continue from the last committed step.

| Goal | Start here |
| --- | --- |
| Build an Agent using a framework | [Spring AI](docs/en/runtime/spring-ai.md) · [AgentScope Java](docs/en/runtime/agentscope.md) · [New adapter](docs/en/runtime/adapter.md) |
| Run a coding harness or delegate a task | [Pi](docs/en/runtime/pi.md) · [Codex](docs/en/runtime/codex.md) · [CLI delegation](docs/en/runtime/pi-codex.md) |
| Host Agents for a team | [Cloud Agents](docs/en/cloud/overview.md) · [Deploy the platform](docs/en/cloud/deployment.md) |
| Share a session across devices | [Agent SDK and clients](docs/en/sdk/overview.md) · [Resume an event stream](docs/en/sdk/events.md) |

## Try a restart

Use Node.js 22.19+ and pnpm 11.22. Run the following in the repository root. The demo uses SQLite, a simulated model and a tool that requires approval.

```bash
pnpm install --frozen-lockfile
pnpm run build
export PATH="$PWD/bin:$PATH"
agentrt serve
```

From a second terminal in the same directory, sign in and submit a task.

```bash
export PATH="$PWD/bin:$PATH"
export AGENTRT_HOME="$PWD/.agentrt/client"
agentrt connect local
sed -n 's/^AGENTRT_TOKEN=//p' .agentrt/local.env | agentrt login
agentrt --agent review new "Recovery demo"
agentrt --agent review send "build" --request demo-1
agentrt --agent review status --window 40
```

Once the Turn is waiting for approval, restart `agentrt serve` with the same data directory. Open [Web Chat](http://127.0.0.1:8100/), sign in with the local user token, open the conversation and approve the tool. Run the last command again. **The Turn ID stays the same as the task reaches `succeeded`.** Resubmit the original input with the same request ID to retrieve its receipt.

## How execution works

![Session and execution APIs, worker and durable storage](docs/assets/runtime.svg)

[Durable Session](docs/en/runtime/sessions.md) owns receipts, history, snapshots and committed events. [Durable Execution](docs/en/runtime/scheduling.md) tracks runnable work, leases, model decisions, tools and waits. An Agent Worker claims a Turn, restores the harness through an adapter, and runs the agent loop. If no compatible worker is available the Turn stays queued.

| Interruption | What happens next |
| --- | --- |
| A submit response is lost | Retry with the same request ID and input. The receipt identifies the original Turn. |
| A worker stops during generation | Reuse committed decisions. An unfinished model request can be retried within its budget. |
| One of several parallel tools finishes | Store the execution receipt and match it to the original call. Resume the remaining work and reassemble results in call order. |
| A write may have succeeded | Check the original execution ID. Retry only when safe. Unverifiable effects require review. |
| A user must approve a tool | Release the execution slot. An authorized user can respond from another device. |
| A client loses its connection | Resume after the last applied event. Reload a snapshot if the cursor has expired. |

A checkpoint contains explicitly saved state. Files need their own durable workspace. Forking a session cannot undo external writes. See [recovery boundaries](docs/en/runtime/recovery.md) and [durable application steps](docs/en/runtime/programs.md).

### Where tools run

Run a local function in the Agent Worker, connect an existing job service through a Connector, or install a Hands Worker where the required network or device is available. During a long remote operation, Runtime preserves the call and wait condition. The Agent Worker can release its slot. Once the result arrives, a compatible Worker can restore the original Turn and return the result to the Harness. See [tool execution environments](docs/en/runtime/tools.md).

## Pick a deployment

![Local, self-hosted and managed deployments](docs/assets/architecture-en.svg)

- **[App Server](docs/en/runtime/app-server.md)** runs an embedded TypeScript or Pi worker, supervises a child process, or leaves execution to a separately deployed worker. Use `agentrt server` to connect a real model.
- **[Shared Runtime](docs/en/runtime/deployment.md)** uses PostgreSQL and independently scalable workers. Integrate [Spring AI](docs/en/runtime/spring-ai.md), [AgentScope Java](docs/en/runtime/agentscope.md), [Pi](docs/en/runtime/pi.md) or [Codex](docs/en/runtime/codex.md). Delegating a task from an outer CLI covers that task only.
- **[Cloud Agents](cloud-agents/README.md)** hosts published agents with a managed Pi fleet. Gateway routes administration to Control Plane and session traffic to Agent Service.

![Cloud Agents routing, authorization and workers](docs/assets/cloud.svg)

## RocketMQ deployment architecture

In a replicated Cloud Agents deployment, **any eligible Pi Worker with a free slot can take a new Turn. Controls for an active Turn must reach its current owner.** Runtime’s [built-in dispatcher](docs/en/runtime/dispatch.md) uses RocketMQ for both delivery patterns and for tool receipts. Scale Pi Workers and Hands Workers independently as demand for inference and tools changes.

![Runtime dispatches through RocketMQ while Pi and Hands claim work over HTTP](docs/assets/dispatch.svg)

| Message path | Topic suffix | Routing |
| --- | --- | --- |
| Runtime → Pi | `turn-ready` | Idle replicas compete on a shared Topic, then claim the Turn from Runtime with the `dispatchId` |
| Runtime → current Pi instance | `turn-owner` | Each instance subscribes to its own LiteTopic by instance ID for steering, pause and cancellation |
| Runtime → Hands | `hands-commands` and `hands-controls` | Hands correlates commands and cancellations using `executionId` as the LiteTopic key |
| Hands → Runtime | `hands-updates` | Hands reports progress and results under the same `executionId`. Completion wakes the original Turn |

**Runtime grants execution rights.** Runtime and Pi connect directly to RocketMQ with the Node.js SDK. Hands uses the Java SDK. Pi uses HTTP to claim Turns, renew leases and commit execution state. Hands claims tool calls over HTTP and checks authorization with Agent Service before starting a tool. Hands sends encrypted receipts through RocketMQ and uses HTTP for receipts larger than 1 MiB. Clients submit requests and subscribe to SSE through Gateway.

**Recovery starts from committed state.** Runtime saves task state and pending dispatches in one PostgreSQL transaction. It can resend notifications after a broker outage. If a Pi instance exits, a compatible replica can take over once the lease expires. When a tool receipt is missing, check the original execution ID before retrying an operation with side effects.

The [Compose configuration](cloud-agents/deploy/runtime.yaml) enables `AGENTRT_DISPATCH=rocketmq`. Use a RocketMQ installation with LiteTopic support and the same MQ namespace for Runtime, Pi and Hands within a deployment. See the [deployment guide](cloud-agents/deploy/README.en.md#cloud-dispatch) and [Topics and consumer groups](cloud-agents/docs/cloud-rocketmq.en.md).

## Build a client

![Applications, CLI, Web Chat and ACP share one session API](docs/assets/modules.svg)

Use [TypeScript](docs/en/sdk/typescript.md) or [Java](docs/en/sdk/java.md) for applications. CLI, Web Chat and ACP can share a session with your code. Each client saves its own position. Use `cursor` for new events and `historyCursor` to page backward. A recent snapshot retains older unfinished work. See [subscription scaling](docs/en/runtime/subscriptions.md).

```ts
import { AgentClient } from "@agentrt/agent-sdk";

const client = await AgentClient.connect({ mode, endpoint, token });
const session = client.open(sessionId);
const receipt = await session.submit(input, { requestId });
for await (const update of session.watch({
  fromSnapshot: true, includeMessages: true, windowSize: 40,
})) {
  await apply(update);
}
```

Use the Agent SDK for session access. Framework maintainers use the [adapter API](docs/en/runtime/adapter.md) to expose execution steps. Teams providing an isolated tool environment implement [Hands](docs/en/runtime/tools.md). Clients only need a user credential for the chosen service.

## Source map

| Area | Contents |
| --- | --- |
| [runtime](runtime/) · [app-server](app-server/) | Core, protocol, storage, server, connectors and local assembly |
| [harnesses](harnesses/) · [workers](workers/) | Framework integrations and processes running agents or tools |
| [sdk](sdk/) · [clients](clients/) | Application clients, adapter and tool authoring APIs, CLI, ACP and Web Chat |
| [cloud-agents](cloud-agents/) | Gateway, Control Plane, Console, Agent Service and managed Hands |
| [deploy](deploy/runtime/) · [examples](examples/) | Deployment templates and runnable examples |
| [docs](docs/README.md) · [website](website/README.md) | Bilingual guides and the versioned site |

Run `pnpm test` for TypeScript builds and contracts. See [platform deployment](cloud-agents/deploy/README.en.md) for additional prerequisites. With Docker available, run `node --test tests/runtime/e2e/subscriptions.test.mjs` to verify failover, fan-out and stalled clients.
