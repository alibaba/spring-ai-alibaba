import { test } from "node:test";
import assert from "node:assert/strict";
import { execFile, spawnSync } from "node:child_process";
import { promisify } from "node:util";
import { mkdir, writeFile, readFile } from "node:fs/promises";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { randomUUID } from "node:crypto";
import { suite, until } from "../../../tests/runtime/e2e/lab.mjs";
import {
  DefaultResourceLoader,
  SettingsManager,
  createAgentSession,
  SessionManager,
  ModelRuntime,
} from "@earendil-works/pi-coding-agent";

const exec = promisify(execFile);
const binary = process.env.AGENTRT_CODEX_BIN ?? "codex";
async function sandbox(t) {
  const lab = await suite(t);
  const file = join(lab.dir, "token");
  await writeFile(file, lab.tokens.alice, { mode: 0o600 });
  const env = {
    HOME: lab.dir,
    AGENTRT_HOME: join(lab.dir, "cli"),
    AGENTRT_CODEX_BIN: binary,
    CODEX_HOME: join(lab.dir, "codex"),
    PATH: process.env.PATH,
    PI_CODING_AGENT_DIR: join(lab.dir, "pi"),
    AGENTRT_URL: lab.server.url,
  };
  await mkdir(env.CODEX_HOME);
  const run = async (...args) => {
    const { stdout } = await exec(
      process.execPath,
      ["clients/cli/dist/index.js", ...args, "--json"],
      { env },
    );
    assert.ok(!stdout.includes(lab.tokens.alice));
    return JSON.parse(stdout);
  };
  const install = (h) =>
    run("install", h, "--agent", "ts", "--token-file", file);
  return { lab, env, run, install, file };
}

test("Pi delegation installation pins the target, authenticates without copying the token and recovers task IDs", async (t) => {
  const { lab, env, run, install, file } = await sandbox(t);
  const report = await run("doctor", "--harness", "pi", "--token-file", file);
  assert.ok(report.authenticated);
  assert.equal(report.adapter.sdk, "1.10.0");
  const first = await install("pi");
  assert.deepEqual(await install("pi"), first);
  assert.ok(!(await readFile(first.path, "utf8")).includes(lab.tokens.alice));
  const loader = new DefaultResourceLoader({
    cwd: lab.dir,
    agentDir: env.PI_CODING_AGENT_DIR,
    settingsManager: SettingsManager.inMemory({}),
    additionalExtensionPaths: [first.path],
    noSkills: true,
    noPromptTemplates: true,
    noThemes: true,
    noContextFiles: true,
  });
  await loader.reload();
  const modelRuntime = await ModelRuntime.create({
    authPath: join(lab.dir, "auth.json"),
    modelsPath: null,
    modelsStorePath: join(lab.dir, "models"),
    refreshOnCreate: false,
  });
  const { session } = await createAgentSession({
    cwd: lab.dir,
    agentDir: env.PI_CODING_AGENT_DIR,
    resourceLoader: loader,
    modelRuntime,
    sessionManager: SessionManager.inMemory(lab.dir),
    settingsManager: SettingsManager.inMemory({}),
  });
  t.after(() => session.dispose());
  await session.bindExtensions({});
  const { extensions, errors } = loader.getExtensions();
  assert.deepEqual(errors, []);
  const ext = extensions.find((e) => e.tools.has("agentrt_start"));
  assert.ok(ext);
  const start = ext.tools.get("agentrt_start").definition;
  const { details: started } = await start.execute("req", {
    input: "Inspect",
    requestId: randomUUID(),
  });
  const page = await run("delegated", "--token-file", file);
  assert.deepEqual(
    page.items.map((t) => t.sessionId),
    [started.sessionId],
  );
  const task = await run("delegated", started.sessionId, "--token-file", file);
  assert.equal(task.turns[0].turnId, started.turnId);
  let shown;
  await ext.commands.get("agentrt-tasks").handler(started.sessionId, {
    ui: { notify: (value) => (shown = JSON.parse(value)) },
  });
  assert.deepEqual(shown, task);
  const previous = "unrelated local extension";
  await writeFile(first.path, previous);
  await assert.rejects(install("pi"), /No files changed/);
  assert.equal(await readFile(first.path, "utf8"), previous);
});

test(
  "Codex registers one MCP server and a restarted client finds delegated work",
  {
    skip: spawnSync(binary, ["--version"]).status !== 0,
  },
  async (t) => {
    const { lab, env, run, install, file } = await sandbox(t);
    const report = await run(
      "doctor",
      "--harness",
      "codex",
      "--token-file",
      file,
    );
    assert.equal(report.adapter.protocol, "app-server-v2");
    await install("codex");
    await install("codex");
    const { stdout } = await exec(binary, ["mcp", "list", "--json"], { env });
    assert.ok(!stdout.includes(lab.tokens.alice));
    const registrations = JSON.parse(stdout);
    assert.equal(registrations.length, 1);
    const { command, args, env: profile } = registrations[0].transport;
    const open = async () => {
      const child = lab.host(command, args, {
        ...env,
        ...profile,
        AGENTRT_TOKEN: "wrong-ambient-token",
      });
      const responses = [];
      createInterface({ input: child.stdout }).on("line", (line) =>
        responses.push(JSON.parse(line)),
      );
      const request = async (id, method, params) => {
        child.stdin.write(
          JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n",
        );
        if (id === undefined) return;
        const answer = await until(() => responses.find((r) => r.id === id));
        assert.equal(answer.error, undefined);
        assert.ok(!answer.result.isError);
        return answer.result;
      };
      const init = await request(1, "initialize", {
        protocolVersion: "2025-06-18",
        clientInfo: { name: "tests", version: "1" },
        capabilities: {},
      });
      assert.ok(init.capabilities.resources);
      await request(undefined, "notifications/initialized", {});
      return { child, request };
    };
    const first = await open();
    const reply = await first.request(2, "tools/call", {
      name: "agentrt_start",
      arguments: { input: "Inspect", requestId: randomUUID() },
    });
    const started = JSON.parse(reply.content[0].text);
    await lab.stop(first.child);
    const second = await open();
    const { resources } = await second.request(2, "resources/list", {});
    assert.equal(resources[0].uri, "agentrt://tasks/" + started.sessionId);
    const { contents } = await second.request(3, "resources/read", {
      uri: resources[0].uri,
    });
    assert.equal(JSON.parse(contents[0].text).turns[0].turnId, started.turnId);
  },
);
