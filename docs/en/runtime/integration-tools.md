---
title: "Integrate business tools"
description: "Declare tools, separate approval from execution and pass a stable execution ID to downstream systems."
---

# Integrate business tools

Before registering a tool, decide what the model can propose, who can approve the call and which process has authority to execute it. Keeping those decisions separate lets a worker release resources during approval and a replacement finish the original call.

## Registration and routing

| Tool location | Supply | Execution |
| --- | --- | --- |
| Spring AI or AgentScope JVM | Tool name, input schema, `route=local` and a tool bean or Toolkit method | The active worker invokes the authorized method |
| Separate network or workspace | `route=hands`, a target and a matching [Hands worker](tools.md) | The executor claims the operation and returns a receipt |
| Long-running job service | A connector for submission, lookup or callbacks | The service owns the job while Runtime tracks its handle and waits |

Check that the framework does not automatically invoke tools before approval. The managed entry point saves the proposed arguments before authorized dispatch. Obtain execution identifiers from trusted context, even if the model supplied fields with the same names.

## Keep evidence for retries

- Read `executionId` from `ToolContext.getContext()` in Spring AI, or `job.executionId()` in Java Hands. Treat it as one business operation downstream.
- If the write completed but the response was lost, look up the original operation. Declare an idempotent retry only when the downstream service deduplicates the same key.
- Even identical tool calls in a batch have separate call IDs. If one finished and the other needs review, only handle the outstanding call.

Verify approval with a read-only tool. Then simulate a [lost receipt](recovery.md) in isolation. Use [application state](programs.md) to retain serializable business progress.
