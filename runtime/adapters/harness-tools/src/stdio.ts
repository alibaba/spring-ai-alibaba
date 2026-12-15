#!/usr/bin/env node
import { Server } from "@modelcontextprotocol/sdk/server/index.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import {
  CallToolRequestSchema,
  ListToolsRequestSchema,
} from "@modelcontextprotocol/sdk/types.js";
import { delegateClient, dispatch, tools } from "./index.js";
const server = new Server(
  { name: "saa", version: "0.1.0" },
  { capabilities: { tools: {} } },
);
const client = delegateClient();
server.setRequestHandler(ListToolsRequestSchema, async () => ({ tools }));
server.setRequestHandler(CallToolRequestSchema, async ({ params }) => {
  try {
    const data = await dispatch(
      client,
      process.env.SAA_AGENT ?? "default",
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
