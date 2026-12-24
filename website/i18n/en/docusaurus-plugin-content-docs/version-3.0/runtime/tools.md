---
title: "Tools and execution environments"
description: "Choose local functions, remote jobs, callbacks or a Hands worker and handle long waits safely."
---

# Tools and execution environments

Run each tool where it can reach its resources with appropriate permissions. The runtime tracks intent, approval, waiting and results. Resource location and isolation requirements determine whether to deploy a separate executor.

| Execution model | Executor | After a process exits |
| --- | --- | --- |
| Local callback | Function in the Agent Worker | Reuse a stored result. A function cannot resume at an arbitrary instruction |
| Existing service | A connector submits a job to a remote service | Query by job handle or accept a callback |
| Independent Hands | A tool worker with environment access | Recover the task or receipt by workspace, target and execution ID |
| Application callback | Trusted app or device | Preserve the wait and verify call identity and response authority |

![Application functions, remote services, isolated executors and device callbacks](/img/docs-3.0/tools.svg)

## Let a long tool finish asynchronously

The agent requests a call and the runtime records its intent. After approval, the service accepts the job and returns a handle. The reasoning instance can exit while waiting. When the result arrives, the runtime wakes the Turn and the harness receives the matching tool result. An existing job service that accepts and tracks work can use a connector directly.

**Asynchronous waiting** frees capacity while a tool runs. **Brain–Hands separation** puts reasoning and tool execution in different environments. They can be used independently or together.

## Connect a Hands worker

The sample [agent declaration](https://github.com/alibaba/spring-ai-alibaba/blob/feat/durable-runtime-standalone/examples/runtime/device-agent.json) and [Hands configuration](https://github.com/alibaba/spring-ai-alibaba/blob/feat/durable-runtime-standalone/examples/runtime/hands.json) match by workspace, tool name and target. The executor needs a dedicated Hands credential.

```bash
export AGENTRT_URL=http://127.0.0.1:8100
export AGENTRT_HANDS_CONFIG="$PWD/examples/runtime/hands.json"
node workers/hands/dist/index.js
```

Set `AGENTRT_HANDS_TOKEN` in the executor environment first. Review `root`, `subjects` and `state`, and configure a matching agent and target on the server. Preserve the state directory for receipt reconciliation after restart. For a personal computer on Cloud Agents, use [device pairing](../cloud/devices.md).

## Run tools in a Java application

When Pi or Codex drives reasoning but a business method must stay in your JVM, add `com.alibaba.agentrt:hands-sdk:0.1.0`. Configure the tool with `route=hands` and a target. Start Hands with credentials scoped to that target.

```java
var hands = new HandsWorker(endpoint, tokenSupplier, databasePath,
    workspaceId, manifest, Map.of("build", buildTool)).start();
```

Keep receipts in a persistent database at `databasePath`. Use `job.executionId()` as the idempotency key. Implement `HandsWorker.Tool.recover` to check the original operation if its receipt goes missing. Leave unverified outcomes pending and close the worker on shutdown.

Run this example from the repository root with Codex installed. It uses a local Responses fixture and a Java tool to verify that the business operation waits for approval.

```bash
mvn -T2 -f runtime/pom.xml -Pagentscope -pl :example-codex -am \
  -Dagentrt.test.cli="$PWD/clients/cli/dist/index.js" \
  -Dagentrt.test.codex="$(command -v codex)" test
```
