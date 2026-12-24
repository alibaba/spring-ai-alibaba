#!/usr/bin/env node
import { connection, selectConnection } from "@agentrt/agent-sdk/node";
import { personalCli } from "./personal.js";
import { localCli } from "./local.js";
import { parseArgs } from "node:util";

async function main() {
  const args = process.argv.slice(2);
  if (["doctor", "install", "delegated"].includes(args[0])) {
    const { developer } = await import("./developer.js");
    return developer(args);
  }
  if (args[0] === "transfer") {
    const { transfer } = await import("./transfer.js");
    return transfer(args.slice(1));
  }
  if (args[0] === "connect") {
    const { values, positionals } = parseArgs({
      args: args.slice(1),
      allowPositionals: true,
      options: { url: { type: "string" }, json: { type: "boolean" } },
    });
    if (positionals.length !== 1)
      throw Error("Usage: agentrt connect local|cloud [--url URL]");
    console.log(JSON.stringify(selectConnection(positionals[0], values.url)));
    return;
  }
  // Worker --mode belongs to the server, separate from the client profile.
  if (["serve", "server"].includes(args[0])) return localCli();
  const flag = args.indexOf("--mode");
  let mode: string | undefined;
  if (flag >= 0) {
    mode = args[flag + 1];
    if (!mode) throw Error("Expected --mode local|cloud");
    process.argv.splice(flag + 2, 2);
  }
  const profile = connection(mode);
  if (!args.length || args.includes("--help") || args[0] === "help")
    console.log(
      `Agent Runtime CLI (agentrt)

Framework & Harness Integrations · standalone Runtime user token
  agentrt server --harness pi|codex            Start a managed local Worker with step recovery
  agentrt doctor [--harness pi|codex]          Check native dependencies and identity
  agentrt install pi|codex --token-file FILE   Delegate selected tasks from an existing CLI
  agentrt delegated [sessionId]                Reopen tasks delegated by the outer CLI

Cloud Agents · platform login at the Gateway, hosted Pi
  agentrt connect cloud --url URL              Select the platform for CLI and ACP
  agentrt new "Discussion" --shared            Create a shared session after login
  agentrt placement --session ID               Review owner, model, tools and restrictions
  agentrt placement harness DEVICE_ID          Preview a change and its digest
  Repeat with --revision N --confirm DIGEST --yes to apply the reviewed change.
  agentrt device run ID --session ID           Run authorized work with a paired device

Clients & Collaboration · CLI, Web Chat, ACP and Agent SDK
  agentrt connect local [--url URL]            Select a local App Server for CLI and ACP
  agentrt --mode local|cloud ...               Select for this command
  agentrt transfer export|inspect|import       Review text and create a new linked session
Changing the connection leaves sessions in place. Cloud device work stays in cloud history.
Selected: ` +
        profile.mode,
    );
  return profile.mode === "local"
    ? localCli(profile.endpoint)
    : personalCli(profile.endpoint);
}
await main().catch((err) => {
  console.error(
    process.argv.includes("--json")
      ? JSON.stringify({ error: err.message, code: err.code ?? "ERROR" })
      : err.message,
  );
  process.exitCode = err.name === "Fault" || (err.code && err.status) ? 2 : 1;
});
