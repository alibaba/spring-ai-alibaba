---
title: "Durable programs and application state"
description: "Compose named model, tool and wait steps while separating private state from public progress."
---

# Durable programs and application state

A process that loads material, waits for confirmation and writes a summary can express that order directly in code. Give each durable operation a stable name. On re-entry the SDK uses recorded results to step through completed operations.

## Compose a Turn

This worker fragment assumes a `definition` that allows a `lookup` tool with `activity: true`. The `adapter` handles model and local tool steps. Register the resulting `agent.handle` with an [AgentWorker](adapter.md).

```ts
import { defineProgram } from "@agentrt/adapter-sdk";

const agent = defineProgram({
  definition, adapter,
  decode: saved => ({ reviewed: String(saved.reviewed ?? "") }),
  *run(ctx) {
    const source = yield* ctx.activity("load", "lookup", { id: ctx.input });
    if (source.failed) return "Lookup failed";
    ctx.publish({ op: "add", path: "/phase", value: "review" });
    const consent = yield* ctx.wait("review", "accepted", 300_000);
    if (consent.timeout || consent.value !== true) return "Review incomplete";
    ctx.state.reviewed = ctx.input;
    const result = yield* ctx.generate("summary", JSON.stringify(source.result));
    return result.decision.text;
  },
});
```

`review` names the step and `accepted` identifies the business signal. Tool approvals are a separate interaction. Use `sleep` for a timed delay. For concurrent calls, `parallel` returns results in declaration order.

## Decide what to store

- `ctx.state` holds private business fields such as the reviewed material ID. Persist stable resource references. Avoid live connections, temporary tokens and entire objects.
- `ctx.publish` exposes only fields intended for members. Patches commit with the next operation or final result. A UI can display progress without parsing model text.

## Change a running program

Step names must be unique and stable within a Turn. Avoid network writes, randomness and wall-clock reads on a replay path. Mismatched names, order, input or public patches suspend work with `program_changed`. Restore a matching worker and publish a new version for new sessions.
