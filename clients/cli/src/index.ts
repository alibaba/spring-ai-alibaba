#!/usr/bin/env node
import { connection, selectConnection } from "@saa/agent-sdk/node";
import { personalCli } from "./personal.js";
import { localCli } from "./local.js";
import { parseArgs } from "node:util";

async function main() {
  const args = process.argv.slice(2);
  if (args[0] === "connect") {
    const { values, positionals } = parseArgs({
      args: args.slice(1),
      allowPositionals: true,
      options: { url: { type: "string" }, json: { type: "boolean" } },
    });
    if (positionals.length !== 1)
      throw Error("Usage: saa connect local|cloud [--url URL]");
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
      "saa connect local|cloud [--url URL]   Save endpoint for CLI and ACP\nsaa serve | server                 Start a local App Server\nsaa --mode local|cloud ...          Select for this command\nSelected: " +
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
