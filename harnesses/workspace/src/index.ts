import { createHash, randomUUID } from "node:crypto";
import { constants, realpathSync, statSync } from "node:fs";
import {
  lstat,
  realpath,
  open,
  mkdir,
  readdir,
  rename,
  rm,
} from "node:fs/promises";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import {
  dirname,
  isAbsolute,
  join,
  matchesGlob,
  relative,
  resolve,
  sep,
} from "node:path";
import type { Handler } from "@agentrt/adapter-sdk";
import { check, type Data, type Binding } from "@agentrt/protocol";

const run = promisify(execFile);
const maxBytes = 1024 * 1024;
const restricted =
  /^(?:\.git|\.agentrt|\.ssh|\.aws|\.env(?:\..*)?|runtime\.db(?:-.*)?|local\.env|\.npmrc|.*\.(?:pem|key))$/i;
const visible = (s: string) => !restricted.test(s) && s !== "node_modules";

export function workspace(path: string) {
  const root = realpathSync(path);
  check(
    statSync(root).isDirectory() && root !== dirname(root),
    "Select a project directory",
  );
  return root;
}
export function binding(root: string) {
  return createHash("sha256").update(root).digest("hex");
}
async function checked(root: string, path: string) {
  check(
    (await lstat(root)).isDirectory() && (await realpath(root)) === root,
    "Workspace moved",
  );
  const full = resolve(root, path);
  const rel = relative(root, full);
  check(
    !isAbsolute(rel) && !rel.split(sep).includes(".."),
    "Outside workspace",
  );
  let current = root;
  for (const segment of rel.split(sep).filter(Boolean)) {
    check(visible(segment), "Restricted path");
    current = join(current, segment);
    const info = await lstat(current).catch((e) => {
      if (e.code !== "ENOENT") throw e;
    });
    check(
      !info || info.isDirectory() || (info.isFile() && info.nlink === 1),
      "Unsafe file",
    );
  }
  return full;
}
async function read(root: string, path: string) {
  const file = await open(
    await checked(root, path),
    constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
  );
  try {
    const stat = await file.stat();
    check(
      stat.isFile() && stat.nlink === 1 && stat.size <= maxBytes,
      "Invalid or oversized file",
    );
    return await file.readFile();
  } finally {
    await file.close();
  }
}

async function write(root: string, path: string, content: string) {
  check(Buffer.byteLength(content) <= maxBytes, "Oversized file");
  const target = await checked(root, path);
  const tmp = join(dirname(target), ".agentrt-" + randomUUID());
  const previous = await lstat(target).catch((e) => {
    if (e.code !== "ENOENT") throw e;
  });
  const fd = await open(tmp, "wx", previous?.mode ?? 0o600);
  try {
    try {
      await fd.writeFile(content);
      await fd.sync();
    } finally {
      await fd.close();
    }
    await rename(tmp, target);
  } finally {
    await rm(tmp, { force: true });
  }
}
async function list(root: string, path: string) {
  const entries = await readdir(await checked(root, path), {
    withFileTypes: true,
  });
  return entries
    .filter((e) => visible(e.name) && (e.isDirectory() || e.isFile()))
    .map((e) => e.name);
}

// Use the same traversal for find and grep. In particular a grep glob must
// never re-enable credentials, linked files or an excluded directory.
async function files(
  root: string,
  cwd: string,
  pattern: string,
  limit: number,
) {
  const found: string[] = [];
  const start = await checked(root, cwd);
  if (!(await lstat(start)).isDirectory()) return [start];
  const stack = [start];
  let budget = 20000;
  while (stack.length && budget > 0) {
    const dir = stack.pop()!;
    for (const name of await list(root, dir)) {
      if (--budget < 0) break;
      const file = join(dir, name);
      const info = await lstat(file);
      if (info.isDirectory()) {
        stack.push(file);
        continue;
      }
      if (!info.isFile() || info.nlink !== 1 || info.size > maxBytes) continue;
      if (
        matchesGlob(relative(cwd, file), pattern) ||
        (!pattern.includes("/") && matchesGlob(name, pattern))
      )
        found.push(file);
      if (found.length >= limit) return found;
    }
  }
  return found;
}
// Snapshot only Markdown resources. Never import host extensions, credential
// stores, package managers, startup scripts or parent-directory instructions.
export async function projectFiles(root: string) {
  const files: Record<string, string> = {};
  let size = 0;
  async function add(path: string) {
    const data = await read(root, path).catch((e) => {
      if (e.code !== "ENOENT") throw e;
    });
    if (!data) return;
    size += data.length;
    check(size <= 256 * 1024, "Project guidance too large");
    files[path] = data.toString();
  }
  await add("AGENTS.md");
  for (const base of [".pi/skills", ".agents/skills", ".pi/prompts"]) {
    const names = await list(root, base).catch((e) => {
      if (e.code !== "ENOENT") throw e;
      return [];
    });
    for (const name of names) {
      if (name.endsWith(".md")) await add(join(base, name));
      else if (
        base !== ".pi/prompts" &&
        (await lstat(join(root, base, name))).isDirectory()
      )
        await add(join(base, name, "SKILL.md"));
    }
  }
  return files;
}

export async function codingTools(root: string, shell: boolean) {
  const pi = await import("@earendil-works/pi-coding-agent");
  const access = async (p: string) => {
    await lstat(await checked(root, p));
  };
  const exists = async (p: string) => {
    try {
      await access(p);
      return true;
    } catch {
      return false;
    }
  };
  const readFile = (p: string) => read(root, p);
  const writeFile = (p: string, s: string) => write(root, p, s);
  const tools = [
    pi.createReadTool(root, { operations: { access, readFile } }),
    pi.createEditTool(root, { operations: { access, readFile, writeFile } }),
    pi.createWriteTool(root, {
      operations: {
        writeFile,
        mkdir: async (p) => {
          await mkdir(await checked(root, p), { recursive: true });
        },
      },
    }),
    pi.createLsTool(root, {
      operations: {
        exists,
        stat: async (p) => lstat(await checked(root, p)),
        readdir: (p) => list(root, p),
      },
    }),
    pi.createFindTool(root, {
      operations: {
        exists,
        glob: (pattern, cwd, options) =>
          files(root, cwd, pattern, Math.min(1000, options.limit)),
      },
    }),
    pi.createGrepTool(root),
    ...(shell ? [pi.createBashTool(root)] : []),
  ];
  const writes = new Set(["edit", "write", "bash"]);
  const definitions: Binding[] = tools.map((t) => ({
    name: t.name,
    description: t.description,
    schema: JSON.parse(JSON.stringify(t.parameters)),
    route: "local",
    metadata: { workspace: binding(root) },
    approval: writes.has(t.name),
    idempotent: !writes.has(t.name),
  }));
  async function execute(call: Data, signal: AbortSignal) {
    const { name, args } = call;
    const tool = tools.find((t) => t.name === name);
    check(tool, "Tool disabled");
    const path = await checked(root, args.path ?? ".");
    const env = { PATH: process.env.PATH, LANG: "C.UTF-8" };
    if (name === "bash") {
      // Deliberate opt-in. Approval authorizes a host command, not a sandbox.
      const { stdout, stderr } = await run(
        "/bin/bash",
        ["--noprofile", "--norc", "-c", args.command],
        {
          cwd: root,
          env,
          signal,
          timeout: Math.min(120, Math.max(1, args.timeout ?? 30)) * 1000,
          maxBuffer: 65536,
        },
      );
      return { stdout, stderr };
    }
    if (name === "grep") {
      const paths = await files(root, path, args.glob ?? "*", 2000);
      const limit = Math.min(200, Math.max(1, Math.floor(args.limit ?? 100)));
      const flags = [
        "-nH",
        args.literal ? "-F" : "-E",
        "-I",
        "-m",
        String(limit),
      ];
      if (args.ignoreCase) flags.push("-i");
      if (args.context)
        flags.push(
          "-C",
          String(Math.min(10, Math.max(0, Math.floor(args.context)))),
        );
      const output: string[] = [];
      const stop = AbortSignal.any([signal, AbortSignal.timeout(10000)]);
      for (let i = 0; i < paths.length && output.length < limit; i += 64) {
        const batch = paths
          .slice(i, i + 64)
          .map((p) => "./" + relative(root, p));
        try {
          const { stdout } = await run(
            "/usr/bin/grep",
            [...flags, "-e", args.pattern, ...batch],
            { cwd: root, env, signal: stop, timeout: 10000, maxBuffer: 65536 },
          );
          output.push(...stdout.trimEnd().split("\n"));
        } catch (e) {
          if ((e as Data).code !== 1) throw e;
        }
      }
      return output.slice(0, limit).join("\n").slice(0, 65536) || "No matches";
    }
    const result = await tool.execute(
      call.callId,
      { ...args, path: relative(root, path) || "." },
      signal,
    );
    return result.content
      .map((c) => (c.type === "text" ? c.text : "[binary]"))
      .join("\n");
  }
  function wrap(next: Handler): Handler {
    return async (work, signal, preview) => {
      if (
        work.phase !== "tools" ||
        !work.locals.every((c) => tools.some((t) => t.name === c.name))
      )
        return next(work, signal, preview);
      const results = [];
      for (const call of work.locals) {
        signal.throwIfAborted();
        const def = work.definition.tools.find((t) => t.name === call.name);
        const executionId = call.executionId;
        try {
          check(
            def?.metadata?.workspace === binding(root) &&
              (!writes.has(call.name) || def.approval),
            "Invalid workspace binding",
          );
          const result = await execute(call, signal);
          results.push({ executionId, result });
        } catch (e) {
          signal.throwIfAborted();
          // A killed command may already have made changes. Let Runtime
          // reconcile its attempt instead of blindly dispatching it again.
          if (call.name === "bash" && (e as Data).killed) throw e;
          results.push({
            executionId,
            failed: true,
            result: {
              error: "Local " + call.name + " failed",
              code: String((e as Data).code ?? "INVALID"),
              ...((e as Data).stderr
                ? { stderr: String((e as Data).stderr).slice(0, 4096) }
                : {}),
            },
          });
        }
      }
      return { kind: "local", results };
    };
  }
  return { definitions, wrap };
}
