import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StreamableHTTPClientTransport } from "@modelcontextprotocol/sdk/client/streamableHttp.js";
import { canonical, check, type Data } from "@agentrt/protocol";
type Operation = {
  signal: AbortSignal;
  job: {
    name: string;
    args: Data;
    binding: { schema: Data };
    executionId: string;
    handle?: string;
  };
};
type Report = {
  status: "running" | "unknown" | "failed" | "succeeded" | "canceled";
  handle?: string;
  result?: unknown;
  reason?: string;
};
type Method = (op: Operation) => Promise<Report>;
type Tool = { run: Method; recover?: Method; cancel?: Method };
const denied = (result: string): Report => ({ status: "failed", result });
const unknown = (reason: string): Report => ({ status: "unknown", reason });
export function mcp(config: Data): Tool {
  const url = new URL(config.url);
  check(
    url.protocol === "https:" ||
      (url.protocol === "http:" &&
        ["127.0.0.1", "localhost"].includes(url.hostname)),
    "HTTPS required for remote MCP",
  );
  async function call(
    op: Operation,
    method: "start" | "query" | "cancel",
  ): Promise<Report> {
    const client = new Client({ name: "agentrt-hands", version: "0.1.0" });
    const token = config.authEnv ? process.env[config.authEnv] : undefined;
    if (config.authEnv && !token)
      return unknown("MCP authorization unavailable");
    const transport = new StreamableHTTPClientTransport(url, {
      requestInit: {
        redirect: "error",
        headers: token ? { authorization: "Bearer " + token } : {},
      },
    });
    try {
      await client.connect(transport);
      const { tools } = await client.listTools();
      const name = config[method];
      const descriptor = tools.find((t) => t.name === name);
      if (!descriptor) return unknown("Configured MCP method was not found");
      if (
        method === "start" &&
        canonical(descriptor.inputSchema) !== canonical(op.job.binding.schema)
      )
        return denied("MCP schema differs from frozen binding");
      const payload =
        method === "start"
          ? op.job.args
          : { executionId: op.job.executionId, handle: op.job.handle };
      const response = await client.callTool(
        {
          name,
          arguments: payload,
          _meta: { "agentrt/executionId": op.job.executionId },
        },
        undefined,
        { signal: op.signal, timeout: 60000 },
      );
      const value = response.structuredContent as Data | undefined;
      if (config.query) {
        if (
          !value ||
          value.executionId !== op.job.executionId ||
          !["succeeded", "failed", "running", "canceled"].includes(value.status)
        )
          return unknown("MCP execution identity or status missing");
        return {
          status: value.status,
          handle: value.handle,
          result: value.result,
        };
      }
      return {
        status: response.isError ? "failed" : "succeeded",
        result: value ?? response.content,
      };
    } finally {
      await client.close().catch(() => {});
    }
  }
  return {
    run: (op) => call(op, "start"),
    recover: config.query ? (op) => call(op, "query") : undefined,
    cancel: config.cancel ? (op) => call(op, "cancel") : undefined,
  };
}
