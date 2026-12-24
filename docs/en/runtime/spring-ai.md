---
title: "Spring AI integration"
description: "Connect a named ChatClient and run an agent worker inside Spring Boot."
---

# Spring AI integration

Configure your model and business tools in Spring Boot. The starter submits calls from selected clients and returns a task receipt. A worker claims the task from Runtime and runs inference with your model and tools.

Prepare the source dependencies and local Runtime using the [Java setup and recovery test](java-starters.md). Use a registered agent definition and its credentials.

## Configure the starter

Add `com.alibaba.agentrt:spring-ai-durable-starter:0.1.0`. Publish an Agent definition with `harness=spring-ai` and `stateVersion=1`. Register tool names, argument schemas, `route=local` and the approval policy. Select the existing `ChatClient`, `ChatModel` and Bean containing `@Tool` methods.

```properties
agentrt.durable.endpoint=${AGENTRT_URL}
agentrt.durable.token=${AGENTRT_TOKEN}
agentrt.durable.worker-token=${AGENTRT_WORKER_TOKEN}
agentrt.durable.agent-id=reviewer
agentrt.durable.version=1
agentrt.durable.clients=reviewClient
agentrt.durable.model-bean=provider
agentrt.durable.tool-beans=reviewTools
agentrt.durable.stream=true
```

Only clients listed in `clients` use the managed entry point. List multiple tool Beans with commas or omit `tool-beans` to discover `ToolCallback` Beans. A submission-only application can omit `worker-token` and run the Worker in another application with execution credentials.

## Submit with ChatClient

```java
Consumer<ManagedTurn> onReceipt = turn -> receipts.put(requestId, turn);
var events = reviewClient.prompt(question)
    .advisors(a -> a.param(DurableTurnAdvisor.SESSION, sessionId)
        .param(DurableTurnAdvisor.REQUEST, requestId)
        .param(DurableTurnAdvisor.BUSINESS, Wire.object().put("project", "docs"))
        .param(DurableTurnAdvisor.RECEIPT, onReceipt))
    .stream().chatClientResponse();
```

Subscribe to `events` to submit. Read provisional deltas from `response.context().get(DurableTurnAdvisor.PREVIEW)`. Only committed output goes to `content()`. Use `call().content()` for synchronous calls. Closing the subscription detaches the observer. Explicit cancellation uses `turn.cancel()`. Tools can read `executionId`, `business` and mutable `appState` from `ToolContext.getContext()`.

Submit a single user text message. The published definition and session supply system instructions, tools and history. Keep the Turn submission advisor off the provider-facing ChatClient inside the Worker.

## Verify a takeover

Require approval for a write and restart the worker while the task waits. [Look up the receipt](../sdk/reference.md) by the original request ID, verify the Turn ID and approve the pending call. For other tools already in flight, check the [recovery rules](recovery.md).
