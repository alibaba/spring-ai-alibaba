#!/usr/bin/env node
import { brokerTransport } from "./rocketmq.js";
import { serveWorker, modelConfig, validate } from "./harness.js";
const env = process.env;
const names = (env.AGENTRT_HARNESSES ?? env.AGENTRT_HARNESS ?? "typescript")
  .split(",")
  .map((s) => s.trim());
const concurrency = Number(env.AGENTRT_CONCURRENCY ?? 1);
if (env.AGENTRT_DISPATCH === "rocketmq" && names.length !== 1)
  throw Error("Use one managed Harness per MQ namespace");
for (const harness of names) {
  validate({ harness, mode: "subprocess", concurrency });
  if (!["pi", "typescript", "codex"].includes(harness))
    throw Error("Use the JVM entry point for " + harness);
}
const url = env.AGENTRT_URL ?? "http://127.0.0.1:8100";
const token = env.AGENTRT_TOKEN;
if (!token) throw Error("Set AGENTRT_TOKEN to the Worker credential");
const shutdown = new AbortController();
for (const sig of ["SIGINT", "SIGTERM"])
  process.on(sig, () => shutdown.abort());
if (process.send) process.once("disconnect", () => shutdown.abort());
let broker: Awaited<ReturnType<typeof brokerTransport>> | undefined;
try {
  broker =
    env.AGENTRT_DISPATCH === "rocketmq"
      ? await brokerTransport(url, token, shutdown, names[0], concurrency)
      : undefined;
  const endpoint = broker ?? url;
  const config = modelConfig(env, url, token);
  await Promise.all(
    names.map((harness) =>
      serveWorker(
        endpoint,
        token,
        harness,
        config,
        concurrency,
        shutdown.signal,
      ),
    ),
  );
} finally {
  shutdown.abort();
  await broker?.close();
  if (process.connected) process.disconnect();
}
