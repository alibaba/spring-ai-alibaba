---
title: "AgentScope Java integration"
description: "Use native Msg and Toolkit APIs to recover model steps and tool calls."
---

# AgentScope Java integration

Provide the model, context middleware and tools in your application. The starter runs the harness in the JVM and records native inputs, tool calls and business state in a standalone runtime.

Prepare the source dependencies and local Runtime using the [Java setup and recovery test](java-starters.md). Use a registered agent definition and its credentials.

## Configure the starter

In a separate application, add `com.alibaba.agentrt:agentscope-durable-starter:0.1.0`. Use a definition with `harness=agentscope-harness` and `stateVersion=1`. Provide `Model` and optional `MiddlewareBase` Beans. Register local tools in a `Toolkit` Bean and provide a workspace that can be mounted again.

```properties
agentrt.agentscope.endpoint=${AGENTRT_URL}
agentrt.agentscope.token=${AGENTRT_TOKEN}
agentrt.agentscope.worker-token=${AGENTRT_WORKER_TOKEN}
agentrt.agentscope.agent-id=reviewer
agentrt.agentscope.version=1
agentrt.agentscope.workspace=${WORKSPACE}
```

Inject `DurableScopeAgent` and retain the same message ID when retrying a business request.

## Submit a native message

```java
var msg = Msg.builderForRole(MsgRole.USER).id(requestId).textContent(question).build();
Mono<Msg> answer = agent.session(sessionId).call(msg);
```

For an immediate receipt, use `agent.session(sessionId).submit(msg, business)` instead. The entry point accepts a single text message. HarnessAgent runs context middleware before inference. Runtime captures native input and owns the execution journal. Native shell and filesystem tools and separate journals are disabled on this path. Approved local calls go through Toolkit.

Read `business` and `workspace` from `RuntimeContext`. Middleware and tools can mutate `context.<ObjectNode>get("appState")` in place. The step commits the explicit JSON state. Application code manages private fields, credentials, process objects and workspace files separately. The samples build separately to avoid conflicting JSON Schema library versions in Spring AI 2.1 and AgentScope 2.1.0-beta2.

## Verify two calls to the same tool

Have the sample request the same tool twice. Stop the first JVM before approval and check both call IDs after restart. Each result should populate its own message. A replacement worker also needs access to the original workspace files.
