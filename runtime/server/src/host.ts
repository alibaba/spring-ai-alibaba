import { Observability } from "./observability.js";
import { managedDispatch } from "./dispatch.js";
import { once } from "node:events";
import { readFileSync } from "node:fs";
import { moveObject, s3 } from "@agentrt/storage";
import { openAtStartup } from "./startup.js";
import {
  projectDeviceWork,
  acceptDeviceDecision,
  validateDeviceCheckpoint,
} from "@agentrt/pi/portable";
import { DurableRuntime } from "@agentrt/core";
import { JobConnector, type ConnectorConfig } from "@agentrt/connectors";
import { parseStrict, type Definition } from "@agentrt/protocol";
import { httpHost } from "./server.js";
import { replaceCredentials, type Access } from "./auth.js";

export type RuntimeConfig = Access & {
  agents: Definition[];
  connectors?: ConnectorConfig[];
};
export async function startRuntime(
  env = process.env,
  supplied?: RuntimeConfig,
  assets?: ReadonlyMap<string, { mime: string; body: Buffer }>,
) {
  const config: RuntimeConfig =
    supplied ??
    parseStrict(
      env.AGENTRT_CONFIG_JSON ??
        readFileSync(env.AGENTRT_CONFIG ?? ".agentrt/config.json", "utf8"),
    );
  if (env.AGENTRT_LOCAL_JOB_URL)
    for (const c of config.connectors ?? [])
      if (c.tenant === "local" && c.target === "ci")
        c.url = env.AGENTRT_LOCAL_JOB_URL;
  if (!config.tokens || Object.keys(config.tokens).some((k) => k.length < 16))
    throw Error("Use unique tokens with at least 16 characters");
  if (env.AGENTRT_DELEGATION_KEY)
    config.delegationKey = env.AGENTRT_DELEGATION_KEY;
  if (config.delegationKey && config.delegationKey.length < 32)
    throw Error("Use at least 32 bytes for delegation");
  if (env.AGENTRT_PLATFORM_KEY) {
    if (Buffer.byteLength(env.AGENTRT_PLATFORM_KEY) < 32)
      throw Error("Use at least 32 bytes for platform delegation");
    config.platformKey = env.AGENTRT_PLATFORM_KEY;
  }
  if (!supplied && !env.AGENTRT_CONFIG_JSON) {
    process.on("SIGHUP", () => {
      try {
        const next = parseStrict(
          readFileSync(env.AGENTRT_CONFIG ?? ".agentrt/config.json", "utf8"),
        );
        replaceCredentials(config, {
          tokens: next.tokens,
          platformKey: env.AGENTRT_PLATFORM_KEY || next.platformKey,
          delegationKey: env.AGENTRT_DELEGATION_KEY || next.delegationKey,
        });
      } catch {
        console.warn(
          "Credential reload rejected, existing credentials retained",
        );
      }
    });
  }
  const mode = env.AGENTRT_MODE ?? "all";
  if (mode !== "all" && mode !== "session" && mode !== "worker")
    throw Error("Invalid AGENTRT_MODE");
  const stats = new Observability(env.OTEL_EXPORTER_OTLP_TRACES_ENDPOINT);
  const objects = s3(env);
  const runtime = new DurableRuntime(
    await openAtStartup(env.DATABASE_URL),
    config.agents,
    Number(env.AGENTRT_LEASE_MS ?? 15000),
    env.AGENTRT_DISPATCH !== "rocketmq" && env.AGENTRT_OUTBOX === "true",
    objects,
    !supplied && env.AGENTRT_DISPATCH === "rocketmq"
      ? {
          harness: env.AGENTRT_HARNESS ?? "pi",
          target: env.AGENTRT_HANDS_TARGET ?? "managed-tools",
        }
      : undefined,
  );
  if (config.platformKey) {
    runtime.deviceAdapters.set("pi", {
      version: "1.10.0",
      validate: validateDeviceCheckpoint,
      project: projectDeviceWork,
      accept: acceptDeviceDecision,
    });
  }
  if (runtime.dispatch && env.AGENTRT_ADMIN_TOKEN) {
    const token = env.AGENTRT_ADMIN_TOKEN;
    if (
      token.length < 32 ||
      Object.hasOwn(config.tokens, token) ||
      token === config.platformKey ||
      token === config.delegationKey
    )
      throw Error(
        "Use a separate Runtime admin token of at least 32 characters",
      );
    const tenant = Object.values(config.tokens).find(
      (p) => p.kind === "hands" && p.dispatch === "rocketmq",
    )?.tenant;
    if (!tenant) throw Error("Missing managed tenant");
    config.tokens[token] = { kind: "admin", subject: "runtime-admin", tenant };
  }
  const dispatch =
    runtime.dispatch && mode !== "session"
      ? managedDispatch(runtime, config, env, stats)
      : undefined;
  const server = httpHost(runtime, config, mode, assets, stats, env);
  const shutdown = new AbortController();
  let sweeping = false;
  let moving = false;
  const offload =
    objects && mode !== "session"
      ? setInterval(async () => {
          if (moving) return;
          moving = true;
          try {
            for (let i = 0; i < 16 && !shutdown.signal.aborted; i++)
              if (!(await moveObject(runtime.db, objects))) break;
          } catch {
            console.warn("Artifact transfer deferred");
          } finally {
            moving = false;
          }
        }, 1500)
      : undefined;
  const sweep =
    mode === "session"
      ? undefined
      : setInterval(async () => {
          if (sweeping) return;
          sweeping = true;
          try {
            await runtime.expireDue();
          } catch {
            console.warn("Deadline sweep deferred");
          } finally {
            sweeping = false;
          }
        }, 1000);
  const jobs =
    mode === "session"
      ? []
      : (config.connectors ?? []).map((c) =>
          new JobConnector(runtime, c).run(shutdown.signal),
        );
  if (dispatch) jobs.push(dispatch(server.pollDispatch, shutdown.signal));
  const ready = once(server, "listening");
  server.listen(Number(env.PORT ?? 8100), env.AGENTRT_HOST ?? "127.0.0.1");
  try {
    await ready;
  } catch (err) {
    await stop();
    throw err;
  }
  const address = server.address();
  if (!address || typeof address === "string")
    throw Error("TCP address required");
  return { server, port: address.port, stop };
  async function stop() {
    if (shutdown.signal.aborted) return;
    shutdown.abort();
    clearInterval(sweep);
    clearInterval(offload);
    server.close();
    server.closeAllConnections();
    await Promise.allSettled(jobs);
    await stats.flush();
    await runtime.close();
  }
}
