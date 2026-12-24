// Copyright 2024-2026 the original author or authors. Apache-2.0.
import test from "node:test";
import assert from "node:assert/strict";
import {
  mkdtemp,
  realpath,
  stat,
  mkdir,
  writeFile,
  rm,
  link,
  symlink,
  rename,
} from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { DeviceHandsClient } from "../sdk/agent/typescript/dist/index.js";
import {
  pairDirectory,
  readDeviceText,
  runDevice,
} from "../sdk/agent/typescript/dist/node.js";

async function fixture(t) {
  const base = await realpath(await mkdtemp(join(tmpdir(), "agentrt-device-")));
  t.after(() => rm(base, { recursive: true, force: true }));
  const root = join(base, "shared");
  await mkdir(root);
  const { dev, ino } = await stat(root);
  return { base, root, dev, ino };
}

test("device reads stay inside the selected directory and return bounded plain text", async (t) => {
  const folder = await fixture(t);
  const { base, root } = folder;
  await mkdir(join(root, "docs"));
  await writeFile(join(root, "docs/版本.md"), "已批准");
  await writeFile(join(root, "empty.txt"), "");
  await writeFile(join(root, "limit.txt"), "a".repeat(65536));
  const read = (path) => readDeviceText(folder, path);
  assert.deepEqual(await read("docs/版本.md"), { content: "已批准" });
  assert.deepEqual(await read("empty.txt"), { content: "" });
  assert.equal((await read("limit.txt")).content.length, 65536);
  await writeFile(join(base, "private.txt"), "private");
  await symlink(base, join(root, "link"));
  await symlink(join(base, "private.txt"), join(root, "sym.txt"));
  await link(join(base, "private.txt"), join(root, "hard.txt"));
  for (const [name, data] of [
    ["other.csv", "text"],
    [".hidden.txt", "text"],
    ["big.txt", "a".repeat(65537)],
    ["zero.txt", "a\0b"],
    ["invalid.md", Buffer.from([0xff])],
  ])
    await writeFile(join(root, name), data);
  for (const path of [
    "../private.txt",
    join(base, "private.txt"),
    "sym.txt",
    "link/private.txt",
    "hard.txt",
    "docs/../empty.txt",
    ".hidden.txt",
    "other.csv",
    "invalid.md",
    "zero.txt",
    "big.txt",
    "missing.txt",
    "C:\\private.txt",
  ]) {
    const result = await read(path);
    assert.ok(result.error && !("content" in result), path);
  }
  await rename(root, join(base, "original"));
  await mkdir(root);
  await writeFile(join(root, "empty.txt"), "replacement");
  assert.ok((await read("empty.txt")).error);
});

test("device transport requires its own credential and a protected endpoint", () => {
  assert.throws(
    () => new DeviceHandsClient("http://example.invalid", "hands_key"),
    /HTTPS/,
  );
  assert.throws(
    () => new DeviceHandsClient("https://example.invalid", "login"),
    /credential/,
  );
});

test("losing a finish response resends the original receipt without rereading the file", async (t) => {
  const { base, root } = await fixture(t);
  const oldHome = process.env.AGENTRT_HOME;
  process.env.AGENTRT_HOME = base;
  t.after(() => {
    if (oldHome === undefined) delete process.env.AGENTRT_HOME;
    else process.env.AGENTRT_HOME = oldHome;
  });
  const endpoint = "https://example.invalid";
  const id = "device_" + "b".repeat(32);
  const token = "hands_device_test";
  const client = { endpoint, pairDevice: async () => ({ id, token }) };
  const file = join(root, "note.txt");
  await writeFile(file, "original");
  assert.deepEqual(await pairDirectory(client, "desk", root), {
    id,
    name: "desk",
    root,
  });
  const stop = new AbortController();
  const job = {
    jobId: "job",
    lease: "lease",
    tool: "device_read_file",
    path: "note.txt",
  };
  const seen = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    assert.equal(String(url), endpoint + "/api/user/device-hands");
    assert.equal(
      new Headers(init.headers).get("authorization"),
      "Bearer " + token,
    );
    const body = JSON.parse(init.body);
    seen.push(body.action);
    if (body.action === "claim") return Response.json({ job });
    if (body.action === "renew")
      return Response.json({ expiresAt: Date.now() + 30000 });
    assert.deepEqual(body, {
      action: "finish",
      jobId: "job",
      lease: "lease",
      content: "original",
    });
    if (seen.length === 3) {
      await writeFile(file, "changed");
      throw new TypeError("Reply lost");
    }
    stop.abort();
    return Response.json({ ok: true });
  });
  await runDevice(
    id,
    AbortSignal.any([stop.signal, AbortSignal.timeout(5000)]),
  );
  assert.deepEqual(seen, ["claim", "renew", "finish", "finish"]);
});
