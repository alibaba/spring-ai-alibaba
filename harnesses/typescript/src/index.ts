#!/usr/bin/env node
import { AgentWorker } from "@saa/adapter-sdk";
import { pathToFileURL } from "node:url";
import { adapter } from "./adapter.js";
export * from "./adapter.js";
if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const env = process.env;
  const stop = new AbortController();
  for (const sig of ["SIGINT", "SIGTERM"])
    process.once(sig, () => stop.abort());
  await new AgentWorker(
    env.SAA_URL ?? "http://127.0.0.1:8100",
    env.SAA_TOKEN!,
    "typescript",
    "1",
    adapter(
      {
        proxy: env.SAA_MODEL_PROXY === "true",
        baseURL:
          env.SAA_MODEL_PROXY === "true"
            ? (env.SAA_URL ?? "http://127.0.0.1:8100") + "/v1"
            : (env.OPENAI_BASE_URL ?? "http://127.0.0.1:9401/v1"),
        apiKey:
          env.SAA_MODEL_PROXY === "true"
            ? env.SAA_TOKEN!
            : (env.OPENAI_API_KEY ?? "local"),
        model: env.SAA_MODEL ?? "fixture",
        stream: env.SAA_STREAM !== "false",
      },
      { echo: async (args) => args },
    ),
  ).run(stop.signal);
}
