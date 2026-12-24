import { constants } from "node:fs";
import {
  open,
  lstat,
  realpath,
  writeFile,
  mkdir,
  readFile,
} from "node:fs/promises";
import { dirname, join, parse, resolve } from "node:path";
import { homedir } from "node:os";
import { Fault } from "./shared.js";
import {
  DeviceHandsClient,
  type DeviceResult,
  type ManagedAgentClient,
} from "./managed.js";
import { delay } from "./shared.js";

export interface Folder {
  root: string;
  dev: number;
  ino: number;
}
interface Pair extends Folder {
  token: string;
  endpoint: string;
}
const keyFile = (id: string) => {
  if (!/^device_[a-f0-9]{32}$/.test(id)) throw Error("Invalid device ID");
  return join(
    process.env.AGENTRT_HOME || join(homedir(), ".agentrt"),
    "managed",
    "devices",
    id + ".json",
  );
};
export async function pairDirectory(
  client: ManagedAgentClient,
  name: string,
  directory: string,
) {
  if (!directory) throw Error("Select a dedicated folder with --root");
  const root = await realpath(resolve(directory));
  const stat = await lstat(root);
  if (
    !stat.isDirectory() ||
    root === parse(root).root ||
    root === (await realpath(homedir()))
  )
    throw Error(
      "Select a dedicated folder, not a home directory or volume root",
    );
  const endpoint = client.endpoint;
  const { id, token } = await client.pairDevice(name);
  const credential: Pair = {
    endpoint,
    token,
    root,
    dev: stat.dev,
    ino: stat.ino,
  };
  try {
    const file = keyFile(id);
    await mkdir(dirname(file), { recursive: true, mode: 0o700 });
    await writeFile(file, JSON.stringify(credential), {
      flag: "wx",
      mode: 0o600,
    });
  } catch (err) {
    await client.revokeDevice(id);
    throw err;
  }
  return { id, name, root };
}

export async function loadPair(id: string): Promise<Pair> {
  const pair: Pair = JSON.parse(await readFile(keyFile(id), "utf8"));
  await verifyDirectory(pair);
  return pair;
}

export async function verifyDirectory(folder: Folder) {
  const s = await lstat(folder.root);
  if (
    !s.isDirectory() ||
    s.dev !== folder.dev ||
    s.ino !== folder.ino ||
    (await realpath(folder.root)) !== folder.root
  )
    throw Error("Folder changed");
}

// Read a bounded regular text file. An approval never authorizes a directory,
// a link, a device, an absolute path, or content outside the paired root.
export async function readDeviceText(
  folder: Folder,
  path: string,
): Promise<DeviceResult> {
  const refused = {
    error:
      "Only visible UTF-8 .md and .txt files up to 64 KiB in the paired folder are allowed",
  };
  const parts = path.split("/");
  if (
    !/\.(txt|md)$/i.test(path) ||
    parts.some((p) => !p || p.startsWith(".") || /[\\:\x00-\x1f]/.test(p))
  )
    return refused;
  try {
    await verifyDirectory(folder);
    let file = folder.root;
    for (const part of parts) {
      file = join(file, part);
      if ((await lstat(file)).isSymbolicLink()) return refused;
    }
    const before = await lstat(file);
    if (
      !before.isFile() ||
      before.nlink !== 1 ||
      before.size > 65536 ||
      (await realpath(file)) !== file
    )
      return refused;
    const handle = await open(
      file,
      constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
    );
    try {
      const stat = await handle.stat();
      if (
        !stat.isFile() ||
        stat.dev !== before.dev ||
        stat.ino !== before.ino ||
        stat.nlink !== 1 ||
        (await realpath(file)) !== file
      )
        return refused;
      await verifyDirectory(folder);
      const data = Buffer.alloc(65537);
      let count = 0;
      while (count < data.length) {
        const { bytesRead } = await handle.read(
          data,
          count,
          data.length - count,
          null,
        );
        if (!bytesRead) break;
        count += bytesRead;
      }
      if (count > 65536 || data.subarray(0, count).includes(0)) return refused;
      return {
        content: new TextDecoder("utf-8", { fatal: true }).decode(
          data.subarray(0, count),
        ),
      };
    } finally {
      await handle.close();
    }
  } catch {
    return refused;
  }
}

export async function runDevice(id: string, signal?: AbortSignal) {
  const pair: Pair = JSON.parse(await readFile(keyFile(id), "utf8"));
  await verifyDirectory(pair);
  const client = new DeviceHandsClient(pair.endpoint, pair.token);
  let attempts = 0;
  const pause = async (ms: number) => {
    if (!signal?.aborted)
      await delay(ms, signal).catch(() => signal?.throwIfAborted());
  };
  const transient = (e: unknown) =>
    e instanceof TypeError ||
    e instanceof DOMException ||
    (e instanceof Fault && e.status >= 500);
  while (!signal?.aborted) {
    try {
      const job = await client.claim();
      attempts = 0;
      if (!job) {
        await pause(1200);
        continue;
      }
      // Check the lease immediately before accessing any file.
      await client.renew(job);
      if (signal?.aborted) return;
      const result: DeviceResult =
        job.tool === "device_read_file"
          ? await readDeviceText(pair, job.path)
          : { error: "Unsupported device tool" };
      // An ambiguous response retries the same receipt, never a second read.
      while (!signal?.aborted) {
        try {
          await client.finish(job, result);
          break;
        } catch (e) {
          if (!transient(e)) throw e;
          await pause(1200);
        }
      }
    } catch (e) {
      if (signal?.aborted) return;
      if (e instanceof Fault && e.status === 409) continue;
      if (!transient(e)) throw e;
      await pause(Math.min(12000, 500 * 2 ** Math.min(5, attempts++)));
    }
  }
}
