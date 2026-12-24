#!/usr/bin/env node
import { readFileSync, realpathSync, mkdirSync } from "node:fs";
import { resolve } from "node:path";
import { HandsWorker, type Tool } from "@agentrt/hands-sdk";
import { id, parseStrict, check } from "@agentrt/protocol";
import { files, sandbox, mcp } from "./plugins.js";

const cfg = parseStrict(
  readFileSync(process.env.AGENTRT_HANDS_CONFIG ?? ".agentrt/hands.json", "utf8"),
);
const root = realpathSync(cfg.root);
const state = resolve(cfg.state ?? ".agentrt/device");
check(
  !state.startsWith(root + "/") && root !== "/" && state !== root,
  "Use a dedicated workspace outside the device database",
);
mkdirSync(state, { recursive: true, mode: 0o700 });
const tools: Record<string, Tool> = Object.create(null);
const builtin = await files(root);
for (const [name, plugin] of Object.entries<any>(cfg.tools)) {
  id(name);
  switch (plugin.type) {
    case "read_file":
    case "list_files":
      tools[name] = builtin[plugin.type];
      break;
    case "sandbox":
      tools[name] = sandbox(root, plugin.image, plugin.command, plugin.timeout);
      break;
    case "mcp":
      tools[name] = mcp(plugin);
      break;
    default:
      throw Error("Unknown tool: " + name);
  }
}
const worker = new HandsWorker({
  endpoint: cfg.endpoint ?? process.env.AGENTRT_URL ?? "http://127.0.0.1:8100",
  token: () =>
    process.env.AGENTRT_HANDS_TOKEN ?? readFileSync(cfg.tokenFile, "utf8").trim(),
  workspace: id(cfg.workspace),
  manifest: cfg.manifest,
  tools,
  database: resolve(state, "executions.db"),
  authorize: (job) =>
    cfg.subjects.includes(job.subject) &&
    job.binding.workspace === cfg.workspace &&
    (!cfg.tools[job.name].approvalRequired || job.binding.approval === true),
});
const stop = new AbortController();
for (const sig of ["SIGINT", "SIGTERM"]) process.once(sig, () => stop.abort());
try {
  await worker.run(stop.signal);
} finally {
  worker.close();
}
