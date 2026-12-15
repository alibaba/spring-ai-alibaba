#!/usr/bin/env node
import { serveWorker, modelConfig, validate } from "./harness.js";
const env = process.env;
const names = (env.SAA_HARNESSES ?? env.SAA_HARNESS ?? "typescript")
  .split(",")
  .map((s) => s.trim());
const concurrency = Number(env.SAA_CONCURRENCY ?? 1);
for (const harness of names) {
  validate({ harness, mode: "subprocess", concurrency });
  if (!["pi", "typescript", "codex"].includes(harness))
    throw Error("Use the JVM entry point for " + harness);
}
const url = env.SAA_URL ?? "http://127.0.0.1:8100";
const token = env.SAA_TOKEN;
if (!token) throw Error("Set SAA_TOKEN to the Worker credential");
const shutdown = new AbortController();
for (const sig of ["SIGINT", "SIGTERM"])
  process.on(sig, () => shutdown.abort());
if (process.send) process.once("disconnect", () => shutdown.abort());
try {
  const config = modelConfig(env, url, token);
  await Promise.all(
    names.map((harness) =>
      serveWorker(url, token, harness, config, concurrency, shutdown.signal),
    ),
  );
} finally {
  shutdown.abort();
  if (process.connected) process.disconnect();
}
