import { createHash } from "node:crypto";
import { AgentSession } from "@agentrt/agent-sdk";
import { runSession, windowSize } from "./session.js";
import {
  existsSync,
  mkdirSync,
  readFileSync,
  writeFileSync,
  renameSync,
} from "node:fs";
import { fileURLToPath } from "node:url";
import { clientHome, connection, localToken } from "@agentrt/agent-sdk/node";
import { basename, join } from "node:path";
import { parseArgs } from "node:util";

import { stdin } from "node:process";
import { AgentClient, type Data, type Snapshot } from "@agentrt/runtime-sdk";

export async function localCli(endpoint?: string) {
  const {
    values: v,
    positionals: [cmd, ...args],
  } = parseArgs({
    allowPositionals: true,
    options: {
      harness: { type: "string" },
      mode: { type: "string" },
      demo: { type: "boolean" },
      workspace: { type: "string" },
      "allow-shell": { type: "boolean" },
      private: { type: "boolean" },
      url: { type: "string" },
      session: { type: "string", short: "s" },
      agent: { type: "string", short: "a" },
      thread: { type: "string", short: "t" },
      request: { type: "string" },
      json: { type: "boolean" },
      follow: { type: "boolean", short: "f" },
      cursor: { type: "string" },
      window: { type: "string" },
      title: { type: "string" },
      help: { type: "boolean", short: "h" },
    },
  });
  const help = `agentrt [--url <url>] [--agent <name>] [--session <id>] [--thread <id>] [--json]
  server [--harness <name>] [--mode embedded|subprocess|remote] [--demo] [--workspace DIR] [--allow-shell]
  doctor [--harness pi|codex]    Check managed integration and identity
  install pi|codex --token-file FILE    Install delegation into an existing CLI
  delegated [sessionId]    Find delegated sessions and turns after disconnect
  serve                 Local demo with an in-process model and job fixture
  login                 Read a bearer token from stdin (or AGENTRT_TOKEN)
  new [title] [--private]           Start a session, remembered by endpoint and working directory
  reference | follow SUBSCRIPTION\n  list | open <id> | status [--window N] | history | events | usage
  send <text> [-f] [--request <id>]     Submit once and optionally follow
  chat | watch [--cursor <id>] [--window N] | turn <id> | graph <id>
  steer <turn> <text> | pause <turn> | resume <turn> | cancel <turn>
  approve <turn> <interaction> | deny <turn> <interaction>
  respond <turn> <interaction> <JSON> | signal <turn> <key> <JSON>
  share <subject> <editor|approver|viewer|revoke>
  checkpoints [after] | restore <position> <expectedPosition> [--request <id>]
  thread <name> | fork <name> [position] | close
  handoff <from> <to> <workspace> <manifestSha256>
  files | upload <path> | download <artifactId> <new-path> | members
Set AGENTRT_URL, AGENTRT_TOKEN or AGENTRT_HOME to override local settings.`;
  const home = clientHome();
  const path = join(home, "client.json");
  function read(): Data {
    try {
      return JSON.parse(readFileSync(path, "utf8"));
    } catch (err) {
      if ((err as NodeJS.ErrnoException).code !== "ENOENT") throw err;
      return { tokens: {}, projects: {} };
    }
  }
  function save(change: (data: Data) => void) {
    const cfg = read();
    change(cfg);
    mkdirSync(home, { recursive: true, mode: 0o700 });
    const tmp = path + "." + crypto.randomUUID();
    writeFileSync(tmp, JSON.stringify(cfg), { mode: 0o600, flag: "wx" });
    renameSync(tmp, path);
  }
  const cfg = read();
  const url = connection(
    "local",
    v.url || endpoint || "http://127.0.0.1:8100",
  ).endpoint;
  const token = localToken(url);
  const agentId = v.agent || process.env.AGENTRT_AGENT || "default";
  const key = JSON.stringify([
    url,
    createHash("sha256")
      .update(token ?? "")
      .digest("hex"),
    process.cwd(),
    agentId,
  ]);
  const threadId = v.thread || "main";
  const client = new AgentClient(url, token ?? "");
  function remember(sid: string) {
    save((c) => {
      c.projects[key] = sid;
    });
    return client.open(sid);
  }
  function print(value: unknown) {
    console.log(
      !v.json && typeof value === "string"
        ? value
        : JSON.stringify(value, null, v.json ? 0 : 2),
    );
  }
  function display(s: Snapshot) {
    if (v.json) return print(s);
    console.log(s.title, "·", s.sessionId, "·", s.role);
    for (const t of s.turns)
      console.log(
        "[" + t.status + "]",
        t.threadId,
        t.turnId,
        "\n›",
        t.input,
        "\n",
        t.output ?? t.reason ?? "",
      );
    for (const a of s.interactions)
      console.log(
        a.name,
        a.status,
        a.interactionId,
        JSON.stringify(a.args ?? {}),
      );
  }
  async function run() {
    if (!cmd || cmd === "help" || v.help) return console.log(help);
    if (cmd === "server" || cmd === "serve") {
      const launcher = ["./app-server.mjs", "../../../app-server/dist/main.js"]
        .map((path) => new URL(path, import.meta.url))
        .find((url) => existsSync(fileURLToPath(url)));
      if (!launcher) throw Error("Install the App Server distribution");
      const { main } = await import(launcher.href);
      await main({
        harness: v.harness,
        workspace: v.workspace,
        "allow-shell": v["allow-shell"],
        mode: v.mode,
        demo: v.demo || cmd === "serve",
      });
      return;
    }
    if (cmd === "login") {
      let input = process.env.AGENTRT_TOKEN || "";
      if (!input) {
        for await (const chunk of stdin) input += chunk;
        input = input.trim();
      }
      await new AgentClient(url, input).list();
      save((c) => {
        c.url = url;
        c.tokens[url] = input;
      });
      return print({ url, authenticated: true });
    }
    if (cmd === "logout") {
      save((c) => {
        delete c.tokens[url];
      });
      return print({ signedOut: true });
    }
    if (!token) throw Error("Run agentrt login or set AGENTRT_TOKEN");
    if (cmd === "list") return print((await client.list()).items);
    if (cmd === "new" || cmd === "open") {
      const session =
        cmd === "open"
          ? client.open(args[0])
          : await client.createSession({
              agentId,
              private: v.private,
              title: v.title || args.join(" ") || "New session",
              sessionId: v.session,
            });
      const snapshot = await session.snapshot(
        undefined,
        undefined,
        v.window !== undefined,
        windowSize(v.window),
      );
      remember(session.sessionId);
      return display(snapshot);
    }
    const sid = v.session || cfg.projects[key];
    if (!sid && !["chat", "send"].includes(cmd))
      throw Error("Select a session with --session or agentrt open");
    const session = sid
      ? client.open(sid)
      : remember(
          (
            await client.createSession({
              agentId,
              private: v.private,
              title: args.join(" ").slice(0, 70) || "New session",
            })
          ).sessionId,
        );
    const base = { threadId, requestId: v.request };
    if (
      await runSession(
        new AgentSession(session),
        cmd,
        args,
        v,
        print,
        async () =>
          display(
            await session.snapshot(
              v.thread,
              undefined,
              v.window !== undefined,
              windowSize(v.window),
            ),
          ),
      )
    )
      return;
    switch (cmd) {
      case "handoff":
        return print(await session.handoff(args[0], args[1], args[2], args[3]));
      case "files":
        return print(await session.artifacts());
      case "members":
        return print(await session.members());
      case "upload":
        return print(
          await session.upload(
            basename(args[0]),
            readFileSync(args[0]).toString("base64"),
            v.request,
          ),
        );
      case "download": {
        const { base64, ...meta } = await session.download(args[0]);
        writeFileSync(args[1], Buffer.from(base64, "base64"), {
          flag: "wx",
          mode: 0o600,
        });
        return print(meta);
      }
      case "receipt":
        return print(await session.receipt(args[0], threadId));
      case "turn":
        return print(await session.turn(args[0]));
      case "graph":
        return print(await session.graph(args[0]));
      case "events":
        return print(
          await session.events({ threadId: v.thread, cursor: v.cursor }),
        );
      case "history":
        return print(
          await session.history({ threadId: v.thread, cursor: v.cursor }),
        );
      case "usage":
        return print(await session.request("usage"));
      case "share":
        return print(await session.share(args[0], args[1] as "editor"));
      case "checkpoints":
        return print(
          await session.checkpoints({ threadId, after: Number(args[0] ?? 0) }),
        );
      case "restore":
        if (!args[0] || !args[1])
          throw Error("Specify a checkpoint and expected head position");
        return print(
          await session.restore(Number(args[0]), Number(args[1]), base),
        );
      case "thread":
      case "fork":
        return print(
          await session.thread(
            args[0],
            cmd === "fork" ? threadId : undefined,
            cmd === "fork" && args[1] ? Number(args[1]) : undefined,
          ),
        );
      case "close":
        return print(await session.close(v.thread));
      case "pause":
      case "resume":
        return print(
          await session.control(args[0], cmd, {
            ...base,
          }),
        );
      case "respond":
        return print(
          await session.control(args[0], "respond", {
            ...base,
            interactionId: args[1],
            result: JSON.parse(args[2]),
          }),
        );
      case "signal":
        return print(
          await session.control(args[0], "signal", {
            ...base,
            key: args[1],
            value: JSON.parse(args[2]),
          }),
        );
      default:
        throw Error("Unknown command. Run agentrt help");
    }
  }
  await run();
}
