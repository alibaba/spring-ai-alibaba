import test from "node:test";
import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { tmpdir } from "node:os";
import {
  connection,
  selectConnection,
  connectProfile,
  managedProfile,
} from "../sdk/agent/typescript/dist/node.js";

test("CLI and ACP reuse the selected endpoint and isolate credentials by mode", async (t) => {
  const home = mkdtempSync(join(tmpdir(), "agentrt-profiles-"));
  const previous = process.env;
  process.env = { AGENTRT_HOME: home };
  t.after(() => {
    process.env = previous;
    rmSync(home, { recursive: true, force: true });
  });
  const endpoint = "http://127.0.0.1:8100";
  const chosen = selectConnection("local", endpoint + "/");
  assert.deepEqual(chosen, { mode: "local", endpoint });
  assert.deepEqual(connection(), chosen);
  writeFileSync(
    join(home, "client.json"),
    JSON.stringify({ tokens: { [endpoint]: "local-token" } }),
  );
  assert.equal((await connectProfile()).cloud, undefined);
  selectConnection("cloud", endpoint);
  await assert.rejects(connectProfile(), /login/);
  managedProfile(endpoint).store("cloud-token", [
    { tenant: "t", name: "n", kind: "personal" },
  ]);
  assert.equal((await connectProfile()).cloud.space.name, "n");
  assert.deepEqual(
    JSON.parse(readFileSync(join(home, "connection.json"), "utf8")),
    { mode: "cloud", endpoint },
  );
  assert.equal(connection("local").mode, "local");
  assert.equal(connection().mode, "cloud");
  for (const bad of [
    "file:///tmp/client",
    "https://user:secret@localhost/",
    "https://localhost/?token=secret",
  ])
    assert.throws(() => selectConnection("local", bad), /Invalid/);
  assert.equal(connection().mode, "cloud");
  selectConnection("local", "http://127.0.0.1:9100");
  await assert.rejects(connectProfile(), /login/);
});
