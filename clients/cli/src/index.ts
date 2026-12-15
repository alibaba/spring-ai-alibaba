#!/usr/bin/env node
import { Fault } from "@saa/agent-sdk";
import { personalCli } from "./personal.js";

await personalCli().catch((err) => {
  console.error(
    process.argv.includes("--json")
      ? JSON.stringify({ error: err.message, code: err.code ?? "ERROR" })
      : err.message,
  );
  process.exitCode = err instanceof Fault ? 2 : 1;
});
