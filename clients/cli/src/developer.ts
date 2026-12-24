import { execFile } from "node:child_process";
import { existsSync } from "node:fs";
import { mkdir, readFile, lstat, writeFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { homedir } from "node:os";
import { fileURLToPath } from "node:url";
import { parseArgs, promisify } from "node:util";
import { connection, localToken } from "@agentrt/agent-sdk/node";
import { AgentClient, id, type Data } from "@agentrt/runtime-sdk";
import { delegatedSessions, delegatedTask } from "@agentrt/harness-tools";
import { inspectCodex } from "@agentrt/codex";

export const developerHelp = `agentrt doctor [--harness pi|codex] [--entry managed|delegate] [--url URL] [--token-file FILE]
agentrt install pi|codex --token-file FILE [--url URL] [--agent ID]
agentrt delegated [sessionId] [--after cursor] [--token-file FILE] [--url URL]

Managed · agentrt server --harness pi|codex runs durable model steps and controls registered tools.
Delegate · install into your existing CLI. Only tasks sent to this Runtime are recoverable.
Use a dedicated Runtime user token file, never a platform key. The installer only stores the file path.`;
const run = promisify(execFile);
function artifact(harness: string) {
  const packed = new URL(
    harness === "pi" ? "./pi-extension.mjs" : "./mcp.mjs",
    import.meta.url,
  );
  if (existsSync(packed)) return packed;
  const source = new URL(import.meta.resolve("@agentrt/harness-tools/pi"));
  const file = harness === "pi" ? source : new URL("./stdio.js", source);
  if (!existsSync(file))
    throw Error(
      "Missing delegation package. Build the workspace or install the full distribution.",
    );
  return file;
}
function codex(args: string[]) {
  return run(process.env.AGENTRT_CODEX_BIN ?? "codex", args, {
    timeout: 15000,
    env: {
      PATH: process.env.PATH,
      HOME: homedir(),
      CODEX_HOME: process.env.CODEX_HOME,
    },
  }).catch(() => {
    throw Error(
      "Cannot configure Codex MCP. Check AGENTRT_CODEX_BIN and codex mcp --help.",
    );
  });
}
async function install(harness: string, env: Record<string, string>) {
  const entry = artifact(harness);
  if (harness === "pi") {
    const directory = join(
      process.env.PI_CODING_AGENT_DIR || join(homedir(), ".pi/agent"),
      "extensions",
    );
    const path = join(directory, "agentrt-durable.ts");
    const code =
      "import {installPi} from " +
      JSON.stringify(entry.href) +
      ";\nexport default function (pi) { installPi(pi, " +
      JSON.stringify(env) +
      "); }\n";
    await mkdir(directory, { recursive: true, mode: 0o700 });
    if (existsSync(path)) {
      if (
        !(await lstat(path)).isFile() ||
        (await readFile(path, "utf8")) !== code
      )
        throw Error("Existing Pi extension differs. No files changed.");
    } else await writeFile(path, code, { flag: "wx", mode: 0o600 });
    return { path, next: "Restart Pi and run /agentrt-tasks" };
  }
  const list = JSON.parse((await codex(["mcp", "list", "--json"])).stdout);
  const existing = list.find((v: Data) => v.name === "agentrt");
  const file = fileURLToPath(entry);
  if (existing) {
    const cfg = existing.transport;
    if (
      !existing.enabled ||
      cfg?.type !== "stdio" ||
      cfg.command !== process.execPath ||
      cfg.args?.length !== 1 ||
      cfg.args[0] !== file ||
      !Object.entries(env).every(([name, value]) => cfg.env?.[name] === value)
    )
      throw Error("Existing Codex MCP server agentrt differs. No changes made.");
  } else {
    const flags = Object.entries(env).flatMap(([key, value]) => [
      "--env",
      key + "=" + value,
    ]);
    await codex(["mcp", "add", "agentrt", ...flags, "--", process.execPath, file]);
  }
  return {
    mcp: "agentrt",
    next: "Restart Codex. Use agentrt_start to delegate and resources/list to reopen.",
  };
}

export async function developer(args: string[]) {
  const {
    values: v,
    positionals: [cmd, arg, ...extra],
  } = parseArgs({
    args,
    allowPositionals: true,
    options: {
      url: { type: "string" },
      agent: { type: "string" },
      harness: { type: "string" },
      entry: { type: "string" },
      "token-file": { type: "string" },
      after: { type: "string" },
      json: { type: "boolean" },
      help: { type: "boolean", short: "h" },
    },
  });
  if (v.help) return console.log(developerHelp);
  const harness = cmd === "install" ? arg : (v.harness ?? "pi");
  const entry = cmd === "doctor" ? (v.entry ?? "managed") : "delegate";
  if (
    extra.length ||
    (cmd === "doctor" && arg) ||
    !["pi", "codex"].includes(harness) ||
    !["managed", "delegate"].includes(entry)
  )
    throw Error(developerHelp);
  const endpoint = connection("local", v.url).endpoint;
  const rawFile = v["token-file"] ?? process.env.AGENTRT_TOKEN_FILE;
  const path = rawFile ? resolve(rawFile) : undefined;
  if (cmd === "install" && !path)
    throw Error(
      "Specify --token-file FILE containing only a scoped Runtime user token",
    );
  if (path) {
    const stat = await lstat(path);
    if (
      !stat.isFile() ||
      stat.size > 16384 ||
      (process.platform !== "win32" && stat.mode & 0o077)
    )
      throw Error("Use a private, regular token file (chmod 600)");
  }
  const input = path
    ? (await readFile(path, "utf8")).trim()
    : localToken(endpoint);
  if (input && /\s/.test(input))
    throw Error("Expected a single Runtime user token");
  const print = (data: unknown) =>
    console.log(JSON.stringify(data, null, v.json ? 0 : 2));
  const report: Data = {
    entry,
    harness,
    endpoint,
    node: process.versions.node,
  };
  if (cmd === "doctor") {
    if (entry === "managed") {
      report.adapter =
        harness === "codex"
          ? await inspectCodex()
          : (await import("@agentrt/pi")).inspectPi();
      report.start = "agentrt server --harness " + harness;
      report.modelConfigured =
        !!process.env.OPENAI_API_KEY && !!process.env.AGENTRT_MODEL;
    } else {
      report.adapter = fileURLToPath(artifact(harness));
      if (harness === "codex") await codex(["mcp", "add", "--help"]);
      report.install = "agentrt install " + harness + " --token-file FILE";
    }
    if (!input)
      return print({
        ...report,
        authenticated: false,
        next: "Run agentrt login against this Runtime or supply --token-file",
      });
  }
  if (!input) throw Error("Run agentrt login or supply --token-file");
  const client = new AgentClient(endpoint, input);
  if (cmd === "delegated") {
    if (arg) return print(await delegatedTask(client, arg));
    return print(await delegatedSessions(client, v.after));
  }
  // Check the caller's session API scope before changing either host's configuration.
  await client.transport.rpc(
    "session",
    "list",
    { limit: 1 },
    AbortSignal.timeout(8000),
  );
  if (cmd === "doctor") return print({ ...report, authenticated: true });
  const agent = id(v.agent ?? process.env.AGENTRT_AGENT ?? "default");
  const done = await install(harness, {
    AGENTRT_AGENT: agent,
    AGENTRT_URL: endpoint,
    AGENTRT_TOKEN_FILE: path!,
  });
  print({ ...report, agent, authenticated: true, ...done });
}
