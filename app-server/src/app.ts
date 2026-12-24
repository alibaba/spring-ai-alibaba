import { spawn } from "node:child_process";
import { existsSync, readFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import { setTimeout as delay } from "node:timers/promises";
import { inspectCodex } from "@agentrt/codex";
import { startRuntime, type RuntimeConfig } from "@agentrt/server";
import { check } from "@agentrt/protocol";
import {
  modelConfig,
  serveWorker,
  validate,
  type Pool,
} from "@agentrt/agent-worker";

function command(harness: string) {
  if (["spring-ai", "agentscope"].includes(harness)) {
    const file = harness + "-worker-0.1.0.jar";
    const jar = [
      "../lib/" + file,
      "../../workers/agent/" + harness + "/target/" + file,
    ]
      .map((p) => fileURLToPath(new URL(p, import.meta.url)))
      .find((p) => existsSync(p));
    check(jar, "Missing " + file);
    return ["java", "-jar", jar];
  }
  const worker = ["./agent-worker.mjs", "../../workers/agent/dist/index.js"]
    .map((p) => fileURLToPath(new URL(p, import.meta.url)))
    .find((p) => existsSync(p));
  check(worker, "Missing Agent Worker entry point");
  return [process.execPath, worker];
}

async function supervise(
  cmd: string[],
  env: NodeJS.ProcessEnv,
  signal: AbortSignal,
) {
  let backoff = 250;
  while (!signal.aborted) {
    const start = Date.now();
    await new Promise<void>((resolve, reject) => {
      const child = spawn(cmd[0], cmd.slice(1), {
        env,
        stdio:
          cmd[0] === process.execPath
            ? ["ignore", "inherit", "inherit", "ipc"]
            : ["ignore", "inherit", "inherit"],
      });
      let timer: NodeJS.Timeout | undefined;
      const stop = () => {
        child.kill("SIGTERM");
        timer = setTimeout(() => child.kill("SIGKILL"), 4000);
      };
      signal.addEventListener("abort", stop, { once: true });
      child.once("error", reject);
      child.once("close", () => {
        signal.removeEventListener("abort", stop);
        clearTimeout(timer);
        resolve();
      });
    });
    if (signal.aborted) return;
    console.warn("Restarting Worker", env.AGENTRT_HARNESS);
    if (Date.now() - start > 30000) backoff = 250;
    await delay(backoff, undefined, { signal }).catch(() => {});
    backoff = Math.min(backoff * 2, 10000);
  }
}

export async function startApp(
  config: RuntimeConfig,
  pools: Pool[],
  env: NodeJS.ProcessEnv = process.env,
) {
  check(
    Array.isArray(pools) && pools.length,
    "At least one Worker pool required",
  );
  check(
    !env.AGENTRT_MODE || env.AGENTRT_MODE === "all",
    "App Server requires both Session and Execution",
  );
  for (const pool of pools) validate(pool);
  for (const agent of config.agents) {
    check(
      pools.some(
        (pool) =>
          pool.harness === agent.harness &&
          (pool.mode === "remote" || agent.stateVersion === "1"),
      ),
      "No compatible Worker pool declared for " + agent.id,
    );
  }
  if (pools.some((p) => p.harness === "codex" && p.mode !== "remote"))
    await inspectCodex(env.AGENTRT_CODEX_BIN);
  const assets = new Map<string, { mime: string; body: Buffer }>();
  for (const [path, name, mime] of [
    ["/", "index.html", "text/html"],
    ["/chat.js", "chat.bundle.js", "text/javascript"],
    ["/chat.css", "chat.css", "text/css"],
  ]) {
    const file = new URL("./" + name, import.meta.url);
    if (existsSync(file)) assets.set(path, { mime, body: readFileSync(file) });
  }
  const runtime = await startRuntime(env, config, assets);
  const address = runtime.server.address();
  const host =
    address && typeof address !== "string" ? address.address : "127.0.0.1";
  const local =
    host === "0.0.0.0"
      ? "127.0.0.1"
      : host === "::"
        ? "[::1]"
        : host.includes(":")
          ? "[" + host + "]"
          : host;
  const url = "http://" + local + ":" + runtime.port;
  const controller = new AbortController();
  const jobs: Promise<void>[] = [];
  let closing: Promise<void> | undefined;
  function stop() {
    return (closing ??= (async () => {
      controller.abort();
      await Promise.allSettled(jobs);
      await runtime.stop();
    })());
  }
  try {
    for (const pool of pools) {
      if (pool.mode === "remote") continue;
      const token = env[pool.tokenEnv ?? "AGENTRT_WORKER_TOKEN"];
      check(token, "Missing Worker credential");
      const transport = runtime.server.workerTransport(token);
      const caps = await transport.rpc("worker", "capabilities");
      check(
        !caps.harnesses || caps.harnesses.includes(pool.harness),
        "Worker not authorized for harness",
      );
      const n = pool.concurrency ?? (pool.mode === "embedded" ? 4 : 1);
      const model = modelConfig(env, url, token);
      check(
        pool.harness !== "codex" || !model.proxy,
        "Codex requires a Responses endpoint",
      );
      if (pool.mode === "embedded") {
        jobs.push(
          serveWorker(
            transport,
            token,
            pool.harness,
            model,
            n,
            controller.signal,
          ),
        );
      } else {
        const cmd = command(pool.harness);
        for (let i = 0; i < n; i++)
          jobs.push(
            supervise(
              cmd,
              {
                PATH: env.PATH,
                HOME: env.HOME,
                JAVA_HOME: env.JAVA_HOME,
                TMPDIR: env.TMPDIR,
                AGENTRT_URL: url,
                AGENTRT_TOKEN: token,
                AGENTRT_HARNESS: pool.harness,
                AGENTRT_MODEL: model.model,
                AGENTRT_STREAM: String(
                  pool.harness !== "agentscope" && model.stream,
                ),
                AGENTRT_MODEL_PROXY: String(model.proxy),
                OPENAI_BASE_URL: model.baseURL,
                OPENAI_API_KEY: model.apiKey,
                AGENTRT_WORKSPACE: model.workspace,
                AGENTRT_ALLOW_SHELL: String(!!model.shell),
                AGENTRT_CODEX_BIN: env.AGENTRT_CODEX_BIN,
              },
              controller.signal,
            ),
          );
      }
    }
  } catch (err) {
    await stop();
    throw err;
  }
  // A fatal identity/transport error must not leave a healthy-looking, idle host.
  const done = Promise.all(jobs).then(() => undefined);
  done.catch(() => stop());
  return { url, stop, done };
}
