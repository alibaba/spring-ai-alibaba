import { tools, delegateClient, dispatch } from "./index.js";
import type { Data } from "@saa/runtime-sdk";
type PiHost = {
  registerTool: (definition: Data) => void;
  appendEntry: (type: string, data: Data) => void;
};
// Loaded with pi -e <path>/pi.js. Only delegated tasks are independent of Pi.
export default function install(pi: PiHost) {
  const client = delegateClient();
  for (const tool of tools) {
    pi.registerTool({
      name: tool.name,
      label: "Durable · " + tool.name,
      description: tool.description,
      parameters: tool.inputSchema,
      async execute(callId: string, args: Data, signal?: AbortSignal) {
        signal?.throwIfAborted();
        const value = await dispatch(
          client,
          process.env.SAA_AGENT ?? "default",
          tool.name,
          args,
        );
        pi.appendEntry("saa-delegation", {
          callId,
          operation: tool.name,
          sessionId: args.sessionId ?? args.requestId,
          turnId: value.turnId,
        });
        return {
          content: [{ type: "text", text: JSON.stringify(value) }],
          details: value,
        };
      },
    });
  }
}
