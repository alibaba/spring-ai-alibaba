import { execFile } from "node:child_process";
import { mkdtemp, readFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { promisify } from "node:util";
import { check } from "@agentrt/protocol";

const run = promisify(execFile);

// Probe the installed binary in a private home. Experimental fields more
// accurately describe compatibility than a version range across CLI builds.
export async function inspectCodex(
  binary = process.env.AGENTRT_CODEX_BIN ?? "codex",
) {
  const dir = await mkdtemp(join(tmpdir(), "agentrt-codex-check-"));
  try {
    const env = { PATH: process.env.PATH, HOME: dir, CODEX_HOME: dir };
    const options = { env, timeout: 15000 };
    const cli = (await run(binary, ["--version"], options)).stdout
      .trim()
      .match(/^codex-cli (\d+\.\d+\.\d+(?:[-+][\w.-]+)?)$/)?.[1];
    check(cli, "Unrecognized Codex CLI version");
    const output = join(dir, "schema");
    await run(
      binary,
      ["app-server", "generate-json-schema", "--experimental", "--out", output],
      options,
    );
    for (const [path, fields] of Object.entries({
      "v2/ThreadStartParams": [
        "dynamicTools",
        "developerInstructions",
        "sandbox",
        "environments",
      ],
      "v2/ThreadResumeParams": ["threadId", "excludeTurns"],
      "v2/TurnStartParams": ["threadId", "input"],
      "v2/TurnInterruptParams": ["threadId", "turnId"],
      DynamicToolCallParams: [
        "threadId",
        "turnId",
        "callId",
        "tool",
        "arguments",
      ],
    })) {
      const schema = JSON.parse(
        await readFile(join(output, path + ".json"), "utf8"),
      );
      check(
        fields.every((name) => schema.properties?.[name]),
        "Missing experimental Codex field on " + path,
      );
    }
    return { cli, protocol: "app-server-v2", stateVersion: "1" };
  } catch (e) {
    if (
      (e as NodeJS.ErrnoException).code === "ENOENT" &&
      (e as NodeJS.ErrnoException).syscall?.startsWith("spawn")
    )
      throw Error("Missing Codex CLI. Install Codex or set AGENTRT_CODEX_BIN.");
    throw Error(
      "Codex app-server protocol is incompatible. Check dynamicTools, thread/resume and the experimental v2 schema.",
    );
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
}
