import { createHash, randomUUID } from "node:crypto";
import { mkdir, lstat, readFile, link, unlink, open } from "node:fs/promises";
import { join } from "node:path";
import { homedir } from "node:os";
import {
  loadPair,
  verifyDirectory,
  readDeviceText,
  type Folder,
} from "./device-worker.js";
import { checkDeviceCredential } from "./managed.js";
import { Fault, delay, type Data } from "./shared.js";
import type { Work } from "@agentrt/runtime-sdk";

type DeviceModel = {
  harness: string;
  stateVersion: string;
  harnessVersion: string;
  endpoint: string;
  execute: (
    work: Work,
    signal: AbortSignal,
    preview: (text: string) => Promise<void>,
  ) => Promise<Data>;
};
export type SessionDeviceOptions = {
  createFiles?: boolean;
  model?: DeviceModel;
};
const digest = (s: string) => createHash("sha256").update(s).digest("hex");
const failed = (error: string) => ({ status: "failed", result: { error } });
const unknown = {
  status: "unknown",
  reason: "Cannot verify the original device write",
};
const exists = async (path: string) =>
  lstat(path).catch((e) => {
    if (e.code !== "ENOENT") throw e;
    return null;
  });

// A private stage and a create-only hard link give crash recovery a verifiable
// inode. Never retry an unconfirmed write against a different file.
async function createText(
  folder: Folder,
  job: Data,
  uid: string,
): Promise<Data> {
  const { path, content } = job.args;
  if (
    !/^[^./\\:\x00-\x1f][^/\\:\x00-\x1f]*\.(md|txt)$/i.test(path) ||
    typeof content !== "string"
  )
    return failed(
      "Only new .md or .txt files directly in the paired directory are permitted",
    );
  const bytes = Buffer.from(content, "base64");
  if (
    bytes.length > 65536 ||
    bytes.includes(0) ||
    bytes.toString("base64") !== content ||
    !bytes.equals(Buffer.from(bytes.toString("utf8")))
  )
    return failed("Expected base64 UTF-8 text up to 64 KiB");
  const stage = join(folder.root, ".agentrt-" + uid),
    dest = join(folder.root, path);
  await verifyDirectory(folder);
  if (job.action === "start") {
    const fp = await open(stage, "wx", 0o600);
    try {
      await fp.writeFile(bytes);
      await fp.sync();
    } finally {
      await fp.close();
    }
    await verifyDirectory(folder);
    try {
      await link(stage, dest);
    } catch (e) {
      if ((e as NodeJS.ErrnoException).code === "EEXIST")
        return failed("File already exists");
      return unknown;
    }
  }
  const [src, out] = await Promise.all([exists(stage), exists(dest)]);
  if (
    !src?.isFile() ||
    !out?.isFile() ||
    src.dev !== out.dev ||
    src.ino !== out.ino ||
    src.size !== bytes.length ||
    !(await readFile(stage)).equals(bytes)
  )
    return unknown;
  return {
    status: "succeeded",
    result: { path, bytes: bytes.length, sha256: digest(bytes.toString()) },
  };
}

export async function applyDeviceTool(
  folder: Folder,
  scope: string,
  job: Data,
  createFiles = false,
): Promise<Data> {
  const uid = digest(JSON.stringify([scope, job.executionId]));
  const dir = join(
    process.env.AGENTRT_HOME || join(homedir(), ".agentrt"),
    "managed",
    "receipts",
  );
  await mkdir(dir, { recursive: true, mode: 0o700 });
  const file = join(dir, uid + ".json"),
    hash = digest(JSON.stringify([job.name, job.args]));
  const prior = async () => {
    const saved = JSON.parse(await readFile(file, "utf8"));
    if (saved.hash !== hash) throw Error("Device execution identity reused");
    return saved.result;
  };
  const clean = async () => {
    if (job.name === "write_file") {
      await verifyDirectory(folder);
      await unlink(join(folder.root, ".agentrt-" + uid)).catch((e) => {
        if (e.code !== "ENOENT") throw e;
      });
    }
  };
  if (await exists(file)) {
    const result = await prior();
    await clean();
    return result;
  }
  if (job.action === "cancel")
    return job.name === "write_file" ? unknown : { status: "canceled" };
  if (typeof job.args?.path !== "string") return failed("File path required");
  let result: Data;
  if (job.name === "read_file") {
    const read = await readDeviceText(folder, job.args.path);
    result =
      read.content === undefined
        ? failed(read.error)
        : {
            status: "succeeded",
            result: { content: Buffer.from(read.content).toString("base64") },
          };
  } else if (job.name === "write_file" && createFiles) {
    try {
      result = await createText(folder, job, uid);
    } catch {
      return unknown;
    }
  } else return failed("Device capability not granted");
  if (result.status === "unknown") return result;
  const tmp = file + "." + randomUUID();
  const out = await open(tmp, "wx", 0o600);
  try {
    await out.writeFile(JSON.stringify({ hash, result }));
    await out.sync();
  } finally {
    await out.close();
  }
  try {
    await link(tmp, file);
  } catch (e) {
    if ((e as NodeJS.ErrnoException).code !== "EEXIST") throw e;
  } finally {
    await unlink(tmp);
  }
  const saved = await prior();
  await clean();
  return saved;
}

/** Runs independently of the selected CLI login. Only the device token is sent. */
export async function runSessionDevice(
  id: string,
  sessionId: string,
  options: SessionDeviceOptions = {},
  signal: AbortSignal = new AbortController().signal,
) {
  const pair = await loadPair(id);
  checkDeviceCredential(pair.endpoint, pair.token);
  if (!/^[a-z0-9][a-z0-9_.:-]{0,127}$/i.test(sessionId))
    throw Error("Invalid session id");
  const endpoint =
    pair.endpoint.replace(/\/$/, "") +
    "/v1/sessions/" +
    encodeURIComponent(sessionId) +
    "/device";
  const tools = ["read_file", ...(options.createFiles ? ["write_file"] : [])];
  const model = options.model;
  const manifest = digest(
    JSON.stringify([
      pair.dev,
      pair.ino,
      tools,
      model?.endpoint,
      model?.harnessVersion,
    ]),
  );
  const workspace = "pair:" + id;
  const rpc = async (data: Data): Promise<Data> => {
    const response = await fetch(endpoint, {
      method: "POST",
      headers: {
        authorization: "Bearer " + pair.token,
        "content-type": "application/json",
      },
      body: JSON.stringify(data),
      signal: AbortSignal.any([signal, AbortSignal.timeout(10000)]),
      redirect: "error",
    });
    if (!response.ok) {
      await response.body?.cancel();
      throw new Fault(
        "DEVICE",
        "Device channel returned " + response.status,
        response.status,
      );
    }
    return (await response.json()) as Data;
  };
  const beat = async () => {
    await verifyDirectory(pair);
    return rpc({
      channel: "heartbeat",
      workspace,
      manifest,
      tools,
      harness: model?.harness,
      stateVersion: model?.stateVersion,
      harnessVersion: model?.harnessVersion,
      modelEndpoint: model ? new URL(model.endpoint).origin : undefined,
    });
  };
  const retry = async (command: Data) => {
    try {
      return await rpc(command);
    } catch (e) {
      if (signal.aborted || (e instanceof Fault && e.status < 500)) throw e;
      return rpc(command);
    }
  };
  let backoff = 300;
  while (!signal.aborted) {
    try {
      const {
        revision: placementRevision,
        leaseMs,
        inference,
        tools: enabled,
      } = await beat();
      const hands = { channel: "hands", placementRevision };
      const channel = { channel: "model", placementRevision };
      const { job } = enabled?.length
        ? await rpc({ ...hands, method: "claim" })
        : {};
      if (job) {
        const lease = {
          ...hands,
          executionId: job.executionId,
          iteration: job.iteration,
        };
        // A missing read receipt would read the file again. Recheck authorization
        // even on recovery. A recovered write only inspects its original evidence.
        const effect =
          job.action === "start" ||
          (job.action === "recover" && job.name === "read_file");
        const { admission, cancel } = await rpc({
          ...lease,
          method: "renew",
          admit: effect,
        });
        if (effect && (admission === "deferred" || cancel)) continue;
        signal.throwIfAborted();
        const outcome =
          effect && admission !== "allowed"
            ? failed("Device operation was not authorized")
            : await applyDeviceTool(
                pair,
                endpoint + ":" + id,
                job,
                options.createFiles,
              );
        await retry({
          ...lease,
          method: "observe",
          receiptId: randomUUID(),
          ...outcome,
        });
        continue;
      }
      const work: Work | undefined =
        model && inference
          ? (await rpc({ ...channel, method: "claim" })).work
          : undefined;
      if (!work || !model) {
        backoff = 300;
        await delay(Math.min(1000, Math.max(100, leaseMs / 3)), signal);
        continue;
      }
      const { threadId, turnId, runId, epoch, revision, operation } = work;
      const lease = {
        ...channel,
        threadId,
        turnId,
        runId,
        epoch,
        revision,
        operation,
      };
      const owner = new AbortController(),
        active = AbortSignal.any([signal, owner.signal]);
      let renewing = false;
      const timer = setInterval(
        async () => {
          if (renewing) return;
          renewing = true;
          try {
            const current = await beat();
            if (
              current.revision !== placementRevision ||
              (await rpc({ ...lease, method: "renew" })).stop
            )
              owner.abort();
          } catch {
            owner.abort();
          } finally {
            renewing = false;
          }
        },
        Math.max(100, Math.floor(leaseMs / 3)),
      );
      try {
        const preview = async (text: string) => {
          if (!active.aborted) await rpc({ ...lease, method: "preview", text });
        };
        let change: Data;
        try {
          const { kind, decision, usage, retry } = await model.execute(
            work,
            active,
            preview,
          );
          change =
            kind === "fail"
              ? { kind, retry: retry !== false }
              : { kind: "response", decision, usage };
        } catch {
          change = { kind: "fail" };
        }
        if (!active.aborted)
          await retry({
            ...lease,
            ...change,
            method: "commit",
            commitId: randomUUID(),
          });
      } finally {
        clearInterval(timer);
        owner.abort();
      }
      backoff = 300;
    } catch (e) {
      if (signal.aborted) return;
      if (
        e instanceof Fault &&
        e.status < 500 &&
        ![408, 409, 429].includes(e.status)
      )
        throw e;
      await delay(backoff, signal).catch(() => {});
      backoff = Math.min(backoff * 2, 8000);
    }
  }
}
