import { AgentClient, id, type Data } from "@agentrt/runtime-sdk";
import { readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";

export function delegateClient(env = process.env) {
  return new AgentClient(env.AGENTRT_URL ?? "http://127.0.0.1:8100", () => {
    const token = env.AGENTRT_TOKEN_FILE
      ? readFileSync(env.AGENTRT_TOKEN_FILE, "utf8").trim()
      : env.AGENTRT_TOKEN;
    if (!token) throw Error("Configure a scoped AGENTRT_TOKEN or AGENTRT_TOKEN_FILE");
    return token;
  });
}
const delegatedTitle = "Delegated · ";
export async function delegatedSessions(client: AgentClient, after?: string) {
  const { items } = await client.list(after);
  return {
    items: items
      .filter((s) => s.title.startsWith(delegatedTitle))
      .map(({ sessionId, title, createdAt, closed }) => ({
        sessionId,
        title,
        createdAt,
        closed,
      })),
    nextCursor: items.length === 100 ? items.at(-1)?.sessionId : undefined,
  };
}
export async function delegatedTask(client: AgentClient, sessionId: string) {
  const snapshot = await client.open(id(sessionId)).snapshot();
  if (!snapshot.title.startsWith(delegatedTitle))
    throw Error("Unknown delegated session");
  return {
    sessionId,
    title: snapshot.title,
    cursor: snapshot.cursor,
    turns: snapshot.turns.map(({ turnId, status }) => ({ turnId, status })),
  };
}

const key = { type: "string", pattern: "^[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,127}$" };
const text = { type: "string", minLength: 1, maxLength: 131072 };
const definition = (name: string, description: string, properties: Data) => ({
  name,
  description,
  inputSchema: {
    type: "object" as const,
    properties,
    required: Object.keys(properties),
    additionalProperties: false,
  },
});
export const tools = [
  definition(
    "agentrt_start",
    "Start an Agent task. Use one stable requestId for every retry of this request. Returns sessionId and turnId.",
    { requestId: key, input: text },
  ),
  definition(
    "agentrt_follow_up",
    "Submit the next question to a delegated session.",
    { sessionId: key, requestId: key, input: text },
  ),
  definition(
    "agentrt_status",
    "Read the state, tool progress and final output for a delegated task.",
    { sessionId: key, turnId: key },
  ),
  definition("agentrt_cancel", "Request cancellation of one delegated task.", {
    sessionId: key,
    turnId: key,
    requestId: key,
  }),
];
export async function dispatch(
  client: AgentClient,
  agent: string,
  name: string,
  args: Data,
) {
  const spec = tools.find((t) => t.name === name);
  if (!spec) throw Error("Unknown operation");
  for (const k of spec.inputSchema.required) if (k !== "input") id(args[k], k);
  if (name !== "agentrt_start") await delegatedTask(client, args.sessionId);
  if (name === "agentrt_start" || name === "agentrt_follow_up") {
    if (typeof args.input !== "string" || !args.input.trim())
      throw Error("Missing input");
    // Session creation and submission have deterministic, independent receipts.
    const session =
      name === "agentrt_start"
        ? await client.createSession({
            agentId: agent,
            sessionId: args.requestId,
            title: delegatedTitle + agent,
          })
        : client.open(args.sessionId);
    return {
      sessionId: session.sessionId,
      ...(await session.submit(args.input, { requestId: args.requestId })),
    };
  }
  const session = client.open(args.sessionId);
  if (name === "agentrt_cancel")
    return session.control(args.turnId, "cancel", {
      requestId: args.requestId,
    });
  const result = await session.turn(args.turnId);
  return {
    sessionId: session.sessionId,
    turnId: result.turnId,
    status: result.status,
    reason: result.reason,
    output: result.output,
    tools: result.tools.map((t) => ({ name: t.name, status: t.status })),
  };
}

// Drop-in options for the Claude Agent SDK. Only the explicit endpoint and token
// reference reach the MCP process. Approvals stay in a first-party client.
export function claudeOptions(
  url: string,
  tokenFile: string,
  agent = "default",
) {
  return {
    mcpServers: {
      agentrt: {
        command: process.execPath,
        args: [fileURLToPath(new URL("./stdio.js", import.meta.url))],
        env: { AGENTRT_URL: url, AGENTRT_TOKEN_FILE: tokenFile, AGENTRT_AGENT: agent },
      },
    },
  };
}
