import {
  tools,
  delegateClient,
  dispatch,
  delegatedTask,
  delegatedSessions,
} from "./index.js";
import type { Data } from "@agentrt/runtime-sdk";
type PiHost = {
  registerCommand?: (
    name: string,
    command: {
      description: string;
      handler: (
        args: string,
        ctx: { ui: { notify: (message: string, type: string) => void } },
      ) => Promise<void>;
    },
  ) => void;
  registerTool: (definition: Data) => void;
  appendEntry: (type: string, data: Data) => void;
};
// Loaded with pi -e <path>/pi.js. Only delegated tasks are independent of Pi.
export default function install(pi: PiHost) {
  installPi(pi, process.env);
}

export function installPi(pi: PiHost, env: NodeJS.ProcessEnv) {
  const client = delegateClient(env);
  pi.registerCommand?.("agentrt-tasks", {
    description: "List delegated sessions or reopen one by session ID",
    async handler(input, ctx) {
      const arg = input.trim();
      const result =
        arg && !arg.startsWith("--after ")
          ? await delegatedTask(client, arg)
          : await delegatedSessions(
              client,
              arg.replace(/^--after /, "") || undefined,
            );
      ctx.ui.notify(JSON.stringify(result, null, 2), "info");
    },
  });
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
          env.AGENTRT_AGENT ?? "default",
          tool.name,
          args,
        );
        pi.appendEntry("agentrt-delegation", {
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
