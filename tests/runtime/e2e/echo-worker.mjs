import { AgentWorker } from "../../../sdk/adapter/typescript/dist/index.js";
const stop = new AbortController();
process.on("SIGTERM", () => stop.abort());
await new AgentWorker(
  process.env.AGENTRT_URL,
  process.env.AGENTRT_TOKEN,
  "echo",
  "1",
  async (w) => {
    if (w.phase === "ready")
      return {
        kind: "prepare",
        checkpoint: { ...w.checkpoint, prompt: w.input },
        consumed: [],
      };
    return {
      kind: "decision",
      decision: { text: "Echo " + w.input, calls: [] },
      checkpoint: w.checkpoint,
    };
  },
).run(stop.signal);
