---
title: "Build a harness adapter"
description: "Claim work, persist model inputs and apply tool results by call ID."
---

# Build a harness adapter

An adapter connects a framework to the execution protocol. Use a [native starter](java-starters.md) to build on an existing Java framework or the [session SDK](../sdk/overview.md) to call a running Agent. For reasoning to resume on another instance, the adapter must export and restore framework state and control when tools actually run.

## Start with a claimable handler

This fragment uses `@agentrt/adapter-sdk`. Register the same agent definition on the server and grant the worker access to its harness. The host supplies `endpoint`, `workerToken` and `signal`.

```ts
import { AgentWorker, defineAgent } from "@agentrt/adapter-sdk";

const definition = {
  id: "counter", version: "1", harness: "counter",
  stateVersion: "1", instructions: "", tools: [],
};

const agent = defineAgent({
  definition,
  decode: saved => ({ count: Number(saved.count ?? 0) }),
  ready(ctx) {
    ctx.state.count += 1;
    return ctx.complete(String(ctx.state.count));
  },
});

const worker = new AgentWorker(
  endpoint, workerToken, definition.harness, definition.stateVersion, agent.handle,
);
await worker.run(signal);
```

`decode` reconstructs state from the committed checkpoint. `complete` supplies the updated state and final output to the execution layer. Use the handler to verify binding and takeover before integrating a full harness.

## Map the native loop to commits

| Phase | Adapter responsibility | Recovery input |
| --- | --- | --- |
| `ready` | Rebuild messages, consume input and steering, prepare model input with `ctx.infer` | Checkpoint and step-specific context |
| `model` | Convert a complete response to text and calls through `ctx.respond` | Saved input for this model step |
| `tools` | Execute approved local calls only and propagate `executionId` | Original call identity and confirmed outcomes |
| `apply` | Insert `ctx.outcomes` into native messages by call ID, then acknowledge with `ctx.apply()` | Unacknowledged result IDs |

An event observed after the framework dispatches a tool cannot enforce approval beforehand. Replace automatic dispatch first. Test two parallel calls with identical names and arguments to ensure their results do not overwrite each other.

## Ownership and versions

`AgentWorker` manages claims, renewals and versioned commits. Stop new side effects on cancellation. Change `stateVersion` for incompatible state formats and keep compatible workers for outstanding tasks. See the [execution protocol](https://github.com/alibaba/spring-ai-alibaba/blob/feat/durable-runtime-standalone/runtime/protocol/openapi.json) for other languages.
