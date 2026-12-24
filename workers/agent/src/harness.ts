import {
  AgentWorker,
  type Handler,
  type WorkerTransport,
} from "@agentrt/adapter-sdk";
import { adapter, type ModelOptions } from "@agentrt/ts-worker/adapter";
import { check } from "@agentrt/protocol";

import { workspace, codingTools } from "@agentrt/workspace";
export type AppModel = ModelOptions & { workspace?: string; shell?: boolean };
export type Mode = "embedded" | "subprocess" | "remote";
export type Pool = {
  harness: string;
  mode: Mode;
  concurrency?: number;
  tokenEnv?: string;
  stateVersion?: string;
};

export function validate(pool: Pool) {
  check(
    ["embedded", "subprocess", "remote"].includes(pool.mode),
    "Unknown Worker mode",
  );
  const n = pool.concurrency ?? 1;
  check(
    Number.isSafeInteger(n) && n >= 1 && n <= 64,
    "Invalid Worker concurrency",
  );
  check(
    typeof pool.harness === "string" &&
      /^[a-zA-Z0-9._-]+$/.test(pool.harness) &&
      pool.harness !== "default",
    "Invalid harness",
  );
  if (pool.mode === "remote") return;
  const node = ["typescript", "pi"];
  check(
    (pool.mode === "embedded"
      ? node
      : [...node, "spring-ai", "agentscope", "codex"]
    ).includes(pool.harness),
    "Unsupported local Harness / mode combination",
  );
  check(
    !pool.stateVersion || pool.stateVersion === "1",
    "Unsupported local checkpoint version",
  );
}

export async function createHandler(
  harness: string,
  config: AppModel,
): Promise<Handler> {
  let native = adapter(config, { echo: async (args) => args });
  if (config.workspace)
    native = (await codingTools(config.workspace, !!config.shell)).wrap(native);
  if (harness === "typescript") return native;
  if (harness === "pi")
    return (await import("@agentrt/pi")).piAdapter(config, native);
  if (harness === "codex")
    return (await import("@agentrt/codex")).codexAdapter(config, native);
  throw Error("Unknown TypeScript Worker harness");
}

export function modelConfig(
  env: NodeJS.ProcessEnv,
  url: string,
  token: string,
): AppModel {
  const proxy = env.AGENTRT_MODEL_PROXY === "true";
  const baseURL = proxy ? url + "/v1" : env.OPENAI_BASE_URL;
  check(
    baseURL && /^https?:\/\//.test(baseURL),
    "Set OPENAI_BASE_URL or AGENTRT_MODEL_PROXY",
  );
  check(env.AGENTRT_MODEL, "Set AGENTRT_MODEL");
  return {
    baseURL,
    workspace: env.AGENTRT_WORKSPACE ? workspace(env.AGENTRT_WORKSPACE) : undefined,
    shell: env.AGENTRT_ALLOW_SHELL === "true",
    model: env.AGENTRT_MODEL,
    proxy,
    apiKey: proxy ? token : (env.OPENAI_API_KEY ?? "local"),
    stream: env.AGENTRT_STREAM !== "false",
  };
}

export async function serveWorker(
  endpoint: string | WorkerTransport,
  token: string,
  harness: string,
  config: AppModel,
  concurrency: number,
  signal: AbortSignal,
) {
  const handle = await createHandler(harness, config);
  await Promise.all(
    Array.from({ length: concurrency }, () =>
      new AgentWorker(endpoint, token, harness, "1", handle).run(signal),
    ),
  );
}
