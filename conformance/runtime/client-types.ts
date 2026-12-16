import { AgentClient } from "../../sdk/agent/runtime-ts/dist/index.js";
declare const client: AgentClient;
const reviews = client.forAgent({
  id: "reviews",
  version: "v1",
  handlers: { review: { concurrency: "queue" } },
});
const session = reviews.open("s");
session.submit("ok", { handler: "review" });
// @ts-expect-error A handler outside the Agent interface cannot be called.
session.submit("typo", { handler: "revieew" });

import { defineProgram, AgentWorker } from "../../sdk/adapter/typescript/dist/index.js";
const { handle } = defineProgram({
  definition: {
    id: "review",
    version: "v1",
    harness: "typed",
    stateVersion: "1",
    instructions: "",
    tools: [],
    modelExecution: "worker",
  },
  decode: (saved) => ({ count: Number(saved.count ?? 0) }),
  *run(ctx) {
    ctx.state.count++;
    const summary = yield* ctx.generate("summary", ctx.input);
    const signal = yield* ctx.wait("approval", "answer", 10_000);
    if (signal.timeout) return "expired";
    const rows = yield* ctx.parallel("entries", [{ name: "lookup", args: {} }]);
    if (!rows[0].failed) return summary.decision.text;
    return "failed";
  },
});
new AgentWorker("http://localhost:8100", "worker", "typed", "1", handle);
