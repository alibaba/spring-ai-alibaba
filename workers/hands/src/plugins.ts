import { open, realpath, readdir } from "node:fs/promises";
import { constants } from "node:fs";
import { resolve, relative, isAbsolute, sep } from "node:path";
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import type { Operation, Report, Tool } from "@agentrt/hands-sdk";
import { check } from "@agentrt/protocol";

const exec = promisify(execFile);
const denied = (result: string): Report => ({ status: "failed", result });
const unknown = (reason: string): Report => ({ status: "unknown", reason });
const within = (folder: string, path: string) => {
  const diff = relative(folder, path);
  return !isAbsolute(diff) && diff !== ".." && !diff.startsWith(".." + sep);
};
export async function files(root: string): Promise<Record<string, Tool>> {
  const folder = await realpath(root);
  async function permitted(path: unknown) {
    if (typeof path !== "string" || isAbsolute(path)) return;
    const candidate = resolve(folder, path);
    if (!within(folder, candidate)) return;
    const actual = await realpath(candidate).catch(() => null);
    if (actual && actual === candidate && within(folder, actual)) return actual;
  }
  return {
    list_files: {
      safeToRepeat: true,
      async run({ job }) {
        const dir = await permitted(job.args.path ?? ".");
        if (!dir) return denied("Directory unavailable");
        const entries = await readdir(dir, { withFileTypes: true });
        return {
          status: "succeeded",
          result: entries
            .filter((e) => !e.isSymbolicLink())
            .slice(0, 500)
            .map((e) => ({
              name: e.name,
              type: e.isDirectory() ? "directory" : "file",
            })),
        };
      },
    },
    read_file: {
      safeToRepeat: true,
      async run({ job }) {
        const path = await permitted(job.args.path);
        if (!path) return denied("File outside the workspace or unavailable");
        const handle = await open(
          path,
          constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
        );
        try {
          const stat = await handle.stat();
          if (!stat.isFile() || stat.size > 512 * 1024)
            return denied("Only regular files up to 512 KiB are supported");
          const bytes = Buffer.alloc(512 * 1024);
          const { bytesRead } = await handle.read(bytes, 0, bytes.length, 0);
          return {
            status: "succeeded",
            result: {
              path: job.args.path,
              mtime: stat.mtime.toISOString(),
              content: bytes.subarray(0, bytesRead).toString("utf8"),
            },
          };
        } finally {
          await handle.close();
        }
      },
    },
  };
}

// Operators supply a fixed image digest and command; input cannot alter Docker arguments.
export function sandbox(
  folder: string,
  image: string,
  argv: string[],
  maxSeconds = 600,
): Tool {
  check(
    /^[\w./:-]+@sha256:[0-9a-f]{64}$/.test(image) &&
      Array.isArray(argv) &&
      argv.length,
    "pin the sandbox image by digest",
  );
  check(!folder.includes(","), "invalid mount");
  const name = (op: Operation) => "agentrt-" + op.job.executionId;
  const docker = async (op: Operation, ...args: string[]) =>
    exec("docker", args, {
      timeout: 20000,
      maxBuffer: 1048576,
      signal: op.signal,
    });
  async function inspect(op: Operation): Promise<Report> {
    const handle = name(op);
    const state = JSON.parse(
      (await docker(op, "inspect", "--format", "{{json .State}}", handle))
        .stdout,
    );
    if (state.Running) {
      if (Date.now() - Date.parse(state.StartedAt) > maxSeconds * 1000)
        await docker(op, "stop", "--time", "3", handle);
      return { status: "running", handle };
    }
    if (state.Status !== "exited")
      return unknown("No terminal container record");
    const logs = await docker(op, "logs", "--tail", "200", handle);
    return {
      status:
        state.ExitCode === 0
          ? "succeeded"
          : op.job.action === "cancel"
            ? "canceled"
            : "failed",
      handle,
      result: {
        exitCode: state.ExitCode,
        output: logs.stdout,
        stderr: logs.stderr,
      },
    };
  }
  return {
    async run(op) {
      await docker(
        op,
        "run",
        "--detach",
        "--name",
        name(op),
        "--label",
        "agentrt.tool=1",
        "--network=none",
        "--read-only",
        "--cap-drop=ALL",
        "--security-opt=no-new-privileges",
        "--user",
        "65534:65534",
        "--cpus",
        "1",
        "--memory",
        "512m",
        "--pids-limit",
        "64",
        "--tmpfs",
        "/tmp:rw,nosuid,nodev,size=128m",
        "--mount",
        "type=bind,src=" + folder + ",dst=/workspace,readonly",
        "--workdir",
        "/workspace",
        image,
        ...argv,
      );
      return inspect(op);
    },
    async recover(op) {
      return inspect(op).catch(() => unknown("Container unavailable"));
    },
    async cancel(op) {
      await docker(op, "stop", "--time", "3", name(op)).catch(() => {});
      return inspect(op).catch(() => unknown("Cancellation unconfirmed"));
    },
  };
}

export { mcp } from "@agentrt/mcp";
