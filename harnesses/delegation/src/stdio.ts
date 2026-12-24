#!/usr/bin/env node
import { Server } from "@modelcontextprotocol/sdk/server/index.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import {
  CallToolRequestSchema,
  ListToolsRequestSchema,
  ListResourcesRequestSchema,
  ReadResourceRequestSchema,
} from "@modelcontextprotocol/sdk/types.js";
import {
  delegateClient,
  dispatch,
  tools,
  delegatedSessions,
  delegatedTask,
} from "./index.js";
const server = new Server(
  { name: "agentrt", version: "0.1.0" },
  { capabilities: { tools: {}, resources: {} } },
);
const client = delegateClient();
server.setRequestHandler(ListResourcesRequestSchema, async ({ params }) => {
  const { items, nextCursor } = await delegatedSessions(client, params?.cursor);
  return {
    resources: items.map((s) => ({
      uri: "agentrt://tasks/" + s.sessionId,
      name: s.title + " · " + s.sessionId,
      mimeType: "application/json",
    })),
    nextCursor,
  };
});
server.setRequestHandler(ReadResourceRequestSchema, async ({ params }) => {
  const uri = params.uri;
  if (!uri.startsWith("agentrt://tasks/")) throw Error("Unknown resource");
  const task = await delegatedTask(client, uri.slice("agentrt://tasks/".length));
  return {
    contents: [
      { uri, mimeType: "application/json", text: JSON.stringify(task) },
    ],
  };
});
server.setRequestHandler(ListToolsRequestSchema, async () => ({ tools }));
server.setRequestHandler(CallToolRequestSchema, async ({ params }) => {
  try {
    const data = await dispatch(
      client,
      process.env.AGENTRT_AGENT ?? "default",
      params.name,
      params.arguments ?? {},
    );
    return { content: [{ type: "text", text: JSON.stringify(data) }] };
  } catch (e) {
    return {
      isError: true,
      content: [
        {
          type: "text",
          text: e instanceof Error ? e.message : "Task unavailable",
        },
      ],
    };
  }
});
await server.connect(new StdioServerTransport());
