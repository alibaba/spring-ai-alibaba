import { spawn, execFileSync } from "node:child_process";
import { once } from "node:events";
import { randomUUID } from "node:crypto";
import {
  mkdirSync,
  mkdtempSync,
  writeFileSync,
  readFileSync,
  rmSync,
} from "node:fs";
import { createServer } from "node:net";
import { resolve } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";
import { AgentClient, Transport } from "../../../sdk/agent/runtime-ts/dist/index.js";
import { fixture } from "./fixture.mjs";

export async function port() {
  const s = createServer().listen(0, "127.0.0.1");
  await once(s, "listening");
  const n = s.address().port;
  await new Promise((r) => s.close(r));
  return n;
}
export async function until(f, ms = 16000) {
  const end = Date.now() + ms;
  let last;
  do {
    try {
      last = await f();
      if (last) return last;
    } catch (e) {
      last = e;
    }
    await sleep(90);
  } while (Date.now() < end);
  throw new Error("timeout: " + last);
}
export const address = (p) => "http://127.0.0.1:" + p;
export function lab(t) {
  mkdirSync(".artifacts", { recursive: true });
  const dir = mkdtempSync(resolve(".artifacts/case-"));
  const id = randomUUID();
  const children = new Set();
  const host = (name, args, env = {}, cwd = process.cwd()) => {
    const proc = spawn(name, args, {
      cwd,
      env: { ...process.env, ...env },
      stdio: ["pipe", "pipe", "pipe"],
    });
    children.add(proc);
    proc.logs = "";
    for (const stream of [proc.stdout, proc.stderr])
      stream?.on("data", (d) => {
        proc.logs = (proc.logs + String(d)).slice(0, 32768);
      });
    proc.on("exit", () => {
      if (proc.exitCode !== null && proc.exitCode !== 0)
        console.error(name, proc.logs.slice(0, 2500));
    });
    return proc;
  };
  const stop = async (proc) => {
    if (proc.exitCode === null && !proc.signalCode) {
      const wait = once(proc, "exit");
      proc.kill("SIGKILL");
      await wait;
    }
  };
  t.after(async () => {
    if (t.passed === false)
      for (const proc of children) console.error(proc.logs.slice(-1100));
    await Promise.all([...children].map(stop));
    rmSync(dir, { force: true, recursive: true });
  });
  return { dir, id, host, stop };
}
export async function pg(t, faults = {}) {
  const pass = randomUUID();
  const id = execFileSync(
    "docker",
    [
      "run",
      "--rm",
      "--detach",
      "-e",
      "POSTGRES_PASSWORD=" + pass,
      "-p",
      "127.0.0.1::5432",
      "postgres:17-alpine",
    ],
    { encoding: "utf8" },
  ).trim();
  t.after(() => execFileSync("docker", ["rm", "-f", id], { stdio: "ignore" }));
  await until(() => {
    execFileSync(
      "docker",
      ["exec", id, "pg_isready", "-h", "127.0.0.1", "-U", "postgres"],
      { stdio: "ignore" },
    );
    return true;
  }, 30000);
  const port = execFileSync("docker", ["port", id, "5432/tcp"], {
    encoding: "utf8",
  })
    .trim()
    .split(":")
    .at(-1);
  // Fault controls can only operate on the database created for this test.
  const sql = (stmt) =>
    execFileSync(
      "docker",
      [
        "exec",
        id,
        "psql",
        "-U",
        "postgres",
        "-d",
        "template1",
        "-v",
        "ON_ERROR_STOP=1",
        "-c",
        stmt,
      ],
      { stdio: "pipe" },
    );
  faults.disconnect = () => {
    sql("ALTER DATABASE postgres WITH ALLOW_CONNECTIONS false");
    sql(
      "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname='postgres'",
    );
  };
  faults.restore = () =>
    sql("ALTER DATABASE postgres WITH ALLOW_CONNECTIONS true");
  return "postgres://postgres:" + pass + "@127.0.0.1:" + port + "/postgres";
}

export function agent(id = "default", harness = "spring-ai", approval = false) {
  return {
    id,
    harness,
    stateVersion: "1",
    version: "1",
    instructions: "Use a tool.",
    tools: [
      {
        route: "connector",
        name: "build",
        description: "Build an artifact",
        target: "ci",
        schema: { type: "object", properties: { project: { type: "string" } } },
        approval,
        idempotent: true,
      },
    ],
  };
}
export async function suite(
  t,
  {
    database,
    extra = [],
    lease = 2300,
    external,
    connectors = true,
    tenant = "local",
    split = false,
    outbox = false,
    mcp,
  } = {},
) {
  const ctx = lab(t);
  const mock = await fixture();
  t.after(() => {
    mock.server.closeAllConnections();
    mock.server.close();
  });
  const tokens = {},
    auth = {};
  for (const [subject, kind] of Object.entries({
    alice: "user",
    bob: "user",
    eve: "user",
    operator: "admin",
    relay: "relay",
    spring: "worker",
    typescript: "worker",
    model: "worker",
    desk: "hands",
  })) {
    const key = randomUUID();
    tokens[subject] = key;
    auth[key] = {
      subject,
      kind,
      tenant,
      ...(subject === "model" ? { workerRole: "model" } : {}),
      ...(kind === "hands" ? { target: "desktop" } : {}),
    };
  }
  const cfg = {
    tokens: auth,
    routes: [
      {
        kind: "model",
        name: "default",
        tenant,
        url: mock.url + "/v1/chat/completions",
        models: ["fixture"],
      },
      { kind: "knowledge", name: "docs", tenant, url: mock.url + "/search" },
    ],
    agents: [
      agent(),
      agent("review", "spring-ai", true),
      agent("ts", "typescript"),
      ...extra,
    ],
    connectors: connectors
      ? [
          { tenant, target: "ci", url: mock.url + "/jobs" },
          ...(mcp ? [{ tenant, ...mcp }] : []),
        ]
      : [],
  };
  const config = resolve(ctx.dir, "config.json");
  writeFileSync(config, JSON.stringify(cfg));
  const db = database ?? resolve(ctx.dir, "state.db");
  const node = async (mode = "all", prevPort = undefined) => {
    const n = prevPort ?? (await port());
    const url = address(n);
    const proc = ctx.host("node", ["runtime/server/dist/index.js"], {
      DATABASE_URL: db,
      PORT: n,
      AGENTRT_CONFIG: config,
      AGENTRT_LEASE_MS: lease,
      AGENTRT_DELEGATION_KEY: external ?? "",
      AGENTRT_MODE: mode,
      AGENTRT_PREVIEW_KEY: ctx.id,
      AGENTRT_OUTBOX: outbox ? "true" : "false",
    });
    await until(async () => (await fetch(url + "/readyz")).ok, 12000);
    return { proc, url, n };
  };
  const server = await node(split ? "session" : "all");
  const coordinator = split ? await node("worker") : server;
  const user = (who = "alice", url = server.url) =>
    new AgentClient(url, tokens[who]);
  const rpc = (who, group, op, d, url = coordinator.url) =>
    new Transport(url, tokens[who]).rpc(group, op, d);
  const worker = (
    type = "spring",
    stream = false,
    proxy = false,
    credential = type,
  ) => {
    const args =
      type === "spring"
        ? ["-jar", "workers/agent/spring-ai/target/spring-ai-worker-0.1.0.jar"]
        : ["harnesses/typescript/dist/index.js"];
    return ctx.host(type === "spring" ? "java" : "node", args, {
      AGENTRT_URL: coordinator.url,
      AGENTRT_TOKEN: tokens[credential],
      AGENTRT_MODEL_PROXY: String(proxy),
      AGENTRT_STREAM: String(stream),
      OPENAI_API_KEY: "test",
      OPENAI_BASE_URL: mock.url + "/v1",
      AGENTRT_MODEL: "fixture",
    });
  };
  return {
    ...ctx,
    mock,
    cfg,
    tokens,
    server,
    coordinator,
    node,
    user,
    rpc,
    worker,
    db,
  };
}
export async function completed(session, turnId, ms = 26000) {
  return until(async () => {
    const view = await session.turn(turnId);
    return ["succeeded", "failed", "canceled"].includes(view.status) && view;
  }, ms);
}
