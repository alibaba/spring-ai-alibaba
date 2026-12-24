import { test } from "node:test";
import assert from "node:assert/strict";
import { once } from "node:events";
import { createInterface } from "node:readline";
import { writeFileSync } from "node:fs";
import { resolve } from "node:path";
import { randomUUID } from "node:crypto";
import { suite, until } from "./lab.mjs";
import { claudeOptions } from "../../../harnesses/delegation/dist/index.js";
import register from "../../../harnesses/delegation/dist/pi.js";

test("MCP client configuration delegates work, Pi extension reopens the same turn", async (t) => {
  const s = await suite(t);
  s.mock.options.calls = [];
  const token = s.dir + "/token";
  writeFileSync(token, s.tokens.alice, { mode: 0o600 });
  const config = claudeOptions(s.server.url, token, "ts").mcpServers.agentrt;
  const mcp = s.host(config.command, config.args, {
    ...config.env,
    AGENTRT_TOKEN: s.tokens.alice,
  });
  const results = [];
  createInterface({ input: mcp.stdout }).on("line", (line) =>
    results.push(JSON.parse(line)),
  );
  const request = async (id, method, params) => {
    mcp.stdin.write(
      JSON.stringify({ jsonrpc: "2.0", method, id, params }) + "\n",
    );
    if (id === undefined) return;
    const response = await until(() => results.find((x) => x.id === id));
    assert.equal(response.error, undefined, JSON.stringify(response.error));
    return response.result;
  };
  await request(1, "initialize", {
    protocolVersion: "2025-06-18",
    capabilities: {},
    clientInfo: { name: "test", version: "1" },
  });
  await request(undefined, "notifications/initialized", {});
  assert.equal((await request(2, "tools/list", {})).tools.length, 4);
  const requestId = randomUUID(),
    params = { name: "agentrt_start", arguments: { input: "run", requestId } };
  const first = JSON.parse(
    (await request(3, "tools/call", params)).content[0].text,
  );
  assert.deepEqual(
    JSON.parse((await request(4, "tools/call", params)).content[0].text),
    first,
  );
  await s.stop(mcp);
  s.worker("typescript");
  const previous = {
    AGENTRT_URL: process.env.AGENTRT_URL,
    AGENTRT_TOKEN: process.env.AGENTRT_TOKEN,
  };
  t.after(() => {
    for (const [k, v] of Object.entries(previous))
      if (v === undefined) delete process.env[k];
      else process.env[k] = v;
  });
  Object.assign(process.env, {
    AGENTRT_URL: s.server.url,
    AGENTRT_TOKEN: s.tokens.alice,
  });
  const registered = {},
    entries = [];
  register({
    registerTool: (spec) => {
      registered[spec.name] = spec;
    },
    appendEntry: (name, data) => entries.push(data),
  });
  const outcome = await until(async () => {
    const r = await registered.agentrt_status.execute("pi-id", {
      sessionId: first.sessionId,
      turnId: first.turnId,
    });
    return r.details.status === "succeeded" && r.details;
  });
  assert.equal(outcome.output, "Hello");
  assert.equal(entries.at(-1).turnId, first.turnId);
  assert.equal(s.mock.prompts.length, 1);
});
