#!/usr/bin/env node
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { parseArgs, parseEnv } from "node:util";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { parseStrict, type Definition } from "@agentrt/protocol";
import type { RuntimeConfig } from "@agentrt/server";
import { startApp } from "./app.js";
import { workspace, codingTools } from "@agentrt/workspace";
import { validate, type Mode, type Pool } from "@agentrt/agent-worker";

function localConfig(
  home: string,
  env: NodeJS.ProcessEnv,
  pools: Pool[],
  demo: boolean,
  tools: Definition["tools"],
): RuntimeConfig {
  const file = join(home, "local.env");
  if (!existsSync(file)) {
    const keys = [
      "TOKEN",
      "REVIEW_TOKEN",
      "WORKER_TOKEN",
      "HANDS_TOKEN",
      "ADMIN_TOKEN",
    ];
    writeFileSync(
      file,
      keys.map((k) => "AGENTRT_" + k + "=" + randomUUID() + "\n").join(""),
      { mode: 0o600, flag: "wx" },
    );
  }
  const saved = parseEnv(readFileSync(file, "utf8")) as Record<string, string>;
  for (const key of [
    "TOKEN",
    "REVIEW_TOKEN",
    "WORKER_TOKEN",
    "HANDS_TOKEN",
    "ADMIN_TOKEN",
  ])
    if (!saved["AGENTRT_" + key]) throw Error("Missing local credential " + key);
  env.AGENTRT_WORKER_TOKEN = saved.AGENTRT_WORKER_TOKEN;
  const harnesses = [...new Set(pools.map((p) => p.harness))];
  const tenant = "local";
  const def: Definition = {
    id: "default",
    version: "1",
    harness: harnesses[0],
    stateVersion: "1",
    instructions: "Assist the user. Report tool results clearly.",
    tools: demo
      ? [
          {
            name: "build",
            description: "Build a project remotely",
            schema: {
              type: "object",
              properties: { project: { type: "string" } },
              required: ["project"],
            },
            route: "connector",
            target: "ci",
            idempotent: true,
          },
        ]
      : tools,
  };
  return {
    tokens: {
      [saved.AGENTRT_TOKEN]: { tenant, kind: "user", subject: "developer" },
      [saved.AGENTRT_REVIEW_TOKEN]: {
        tenant,
        kind: "user",
        subject: "reviewer",
        agentIds: [],
      },
      [saved.AGENTRT_WORKER_TOKEN]: {
        tenant,
        kind: "worker",
        subject: "app",
        harnesses,
      },
      [saved.AGENTRT_HANDS_TOKEN]: {
        tenant,
        kind: "hands",
        subject: "desktop",
        target: "desktop",
      },
      [saved.AGENTRT_ADMIN_TOKEN]: { tenant, kind: "admin", subject: "operator" },
    },
    agents: [
      def,
      ...harnesses.map((harness) => ({ ...def, id: harness, harness })),
      ...(demo
        ? [
            {
              ...def,
              id: "review",
              tools: [{ ...def.tools[0], approval: true }],
            },
          ]
        : []),
    ],
    connectors: demo
      ? [{ tenant, target: "ci", url: env.AGENTRT_LOCAL_JOB_URL! }]
      : [],
  };
}

export async function main(
  options: {
    harness?: string;
    mode?: string;
    demo?: boolean;
    workspace?: string;
    "allow-shell"?: boolean;
  } = {},
) {
  const env = { ...process.env };
  // CLI profiles do not select a Runtime service role.
  if (env.AGENTRT_MODE === "local" || env.AGENTRT_MODE === "cloud") delete env.AGENTRT_MODE;
  if (options.workspace) env.AGENTRT_WORKSPACE = options.workspace;
  if (options["allow-shell"]) env.AGENTRT_ALLOW_SHELL = "true";
  if (env.AGENTRT_ALLOW_SHELL === "true" && !env.AGENTRT_WORKSPACE)
    throw Error("Shell execution requires an explicit workspace");
  const home = env.AGENTRT_APP_HOME ?? ".agentrt";
  mkdirSync(home, { recursive: true, mode: 0o700 });
  env.DATABASE_URL ??= join(home, "runtime.db");
  env.PORT = env.AGENTRT_LOCAL_PORT ?? env.PORT ?? "8100";
  const harness = options.harness ?? env.AGENTRT_HARNESS ?? "typescript";
  const mode =
    options.mode ??
    env.AGENTRT_WORKER_MODE ??
    (["typescript", "pi"].includes(harness) ? "embedded" : "subprocess");
  const pools: Pool[] = env.AGENTRT_WORKERS
    ? JSON.parse(env.AGENTRT_WORKERS)
    : [
        {
          harness,
          mode: mode as Mode,
          concurrency: Number(
            env.AGENTRT_CONCURRENCY ?? (mode === "embedded" ? 4 : 1),
          ),
        },
      ];
  if (!Array.isArray(pools) || !pools.length)
    throw Error("AGENTRT_WORKERS must contain at least one pool");
  for (const pool of pools) validate(pool);
  let fixture: import("node:http").Server | undefined;
  const closeFixture = () => {
    fixture?.close();
    fixture?.closeAllConnections();
  };
  try {
    if (options.demo) {
      const path = import.meta.url.endsWith(".mjs")
        ? "./fixture.mjs"
        : "../../tests/runtime/e2e/fixture.mjs";
      const service = await (
        await import(new URL(path, import.meta.url).href)
      ).fixture(Number(env.AGENTRT_FIXTURE_PORT ?? 0));
      fixture = service.server;
      env.OPENAI_BASE_URL = service.url + "/v1";
      env.OPENAI_API_KEY = "fixture";
      env.AGENTRT_MODEL = "fixture";
      env.AGENTRT_LOCAL_JOB_URL = service.url + "/jobs";
    }
    const config =
      env.AGENTRT_CONFIG_JSON ??
      (env.AGENTRT_CONFIG ? readFileSync(env.AGENTRT_CONFIG, "utf8") : undefined);
    const tools =
      env.AGENTRT_WORKSPACE && !config && !options.demo
        ? (
            await codingTools(
              workspace(env.AGENTRT_WORKSPACE),
              env.AGENTRT_ALLOW_SHELL === "true",
            )
          ).definitions
        : [];
    if (
      tools.length &&
      pools.some((p) => !["typescript", "pi", "codex"].includes(p.harness))
    )
      throw Error("Workspace tools require a TypeScript, Pi or Codex Worker");
    const server = await startApp(
      config
        ? parseStrict(config)
        : localConfig(home, env, pools, !!options.demo, tools),
      pools,
      env,
    );
    const stop = async () => {
      await server.stop().finally(closeFixture);
      process.off("SIGINT", stop);
      process.off("SIGTERM", stop);
    };
    for (const sig of ["SIGINT", "SIGTERM"]) process.on(sig, stop);
    server.done.catch((err) => {
      console.error(err.message);
      process.exitCode = 1;
      closeFixture();
    });
    console.log(
      "Agent App Server · Runtime",
      server.url,
      pools.map((p) => p.harness + "/" + p.mode).join(", "),
      config ? "" : "· user token in " + join(home, "local.env"),
    );
    return { ...server, stop };
  } catch (err) {
    closeFixture();
    throw err;
  }
}
if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const { values } = parseArgs({
    options: {
      harness: { type: "string" },
      mode: { type: "string" },
      demo: { type: "boolean" },
      workspace: { type: "string" },
      "allow-shell": { type: "boolean" },
    },
  });
  await main(values);
}
