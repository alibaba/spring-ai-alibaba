import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

function invoke(t, client, command, args, input) {
  const root = new URL("../../clients/" + client + "/", import.meta.url);
  const { bin } = JSON.parse(
    readFileSync(new URL("package.json", root), "utf8"),
  );
  assert.ok(bin[command], "Missing executable " + command);
  const home = mkdtempSync(join(tmpdir(), "agentrt-"));
  t.after(() => rmSync(home, { recursive: true, force: true }));
  return execFileSync(
    process.execPath,
    [fileURLToPath(new URL(bin[command], root)), ...args],
    {
      env: { AGENTRT_HOME: home, AGENTRT_MODE: "local", AGENTRT_TOKEN: "test-token" },
      encoding: "utf8",
      input,
    },
  );
}

test("agentrt help uses the installed command in both modes", (t) => {
  for (const mode of ["local", "cloud"]) {
    const help = invoke(t, "cli", "agentrt", ["--mode", mode, "--help"]);
    assert.match(help, /Agent Runtime CLI \(agentrt\)/);
    assert.match(help, /agentrt new "Discussion" --shared/);
    assert.match(help, /^agentrt \[--url /m);
  }
});

test("agentrt-acp identifies itself to the editor", (t) => {
  const request = {
    jsonrpc: "2.0",
    id: 1,
    method: "initialize",
    params: { protocolVersion: 1 },
  };
  const response = invoke(
    t,
    "acp",
    "agentrt-acp",
    [],
    JSON.stringify(request) + "\n",
  );
  assert.equal(JSON.parse(response).result.agentInfo.name, "agentrt-acp");
});
