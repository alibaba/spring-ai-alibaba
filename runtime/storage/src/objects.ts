import { AwsClient } from "aws4fetch";
import { createHash } from "node:crypto";
import type { Database, Transaction } from "./index.js";

export interface ObjectStore {
  put(key: string, data: Uint8Array): Promise<void>;
  read(key: string): Promise<Uint8Array>;
  remove(key: string): Promise<void>;
}

export function s3(env: NodeJS.ProcessEnv): ObjectStore | undefined {
  if (!env.AGENTRT_OBJECT_URL) return;
  const root = new URL(env.AGENTRT_OBJECT_URL);
  if (
    (root.protocol !== "https:" &&
      !(root.protocol === "http:" && env.AGENTRT_ALLOW_HTTP_OBJECTS === "true")) ||
    root.username ||
    root.password ||
    root.search ||
    root.hash
  )
    throw Error("Expected an HTTPS bucket URL");
  if (!env.AGENTRT_OBJECT_ACCESS_KEY || !env.AGENTRT_OBJECT_SECRET_KEY)
    throw Error("Missing object store credentials");
  const client = new AwsClient({
    accessKeyId: env.AGENTRT_OBJECT_ACCESS_KEY,
    secretAccessKey: env.AGENTRT_OBJECT_SECRET_KEY,
    sessionToken: env.AGENTRT_OBJECT_SESSION_TOKEN,
    region: env.AGENTRT_OBJECT_REGION || "us-east-1",
    service: "s3",
    retries: 0,
  });
  const send = async (key: string, method: string, data?: Uint8Array) => {
    if (!/^[0-9a-f]{64}\/[0-9a-f-]{36}$/.test(key))
      throw Error("Bad storage key");
    const target = root.href.replace(/\/$/, "") + "/" + key;
    const request = await client.sign(target, {
      method,
      body: data ? new Uint8Array(data) : undefined,
      redirect: "error",
      signal: AbortSignal.timeout(4000),
    });
    const response = await fetch(request);
    if (!response.ok && !(method === "DELETE" && response.status === 404)) {
      await response.body?.cancel();
      throw Error("Object store returned " + response.status);
    }
    return response;
  };
  return {
    async put(key, data) {
      await (await send(key, "PUT", data)).body?.cancel();
    },
    async read(key) {
      const response = await send(key, "GET");
      const chunks: Uint8Array[] = [];
      let length = 0;
      const reader = response.body!.getReader();
      try {
        for (;;) {
          const { value, done } = await reader.read();
          if (done) break;
          length += value.byteLength;
          if (length > 2097152) throw Error("Oversized object");
          chunks.push(value);
        }
      } finally {
        await reader.cancel();
      }
      return Buffer.concat(chunks);
    },
    async remove(key) {
      await (await send(key, "DELETE")).body?.cancel();
    },
  };
}

function objectKey(tenant: string, artifactId: string) {
  return createHash("sha256").update(tenant).digest("hex") + "/" + artifactId;
}

// Purge and cleanup are separated by a durable deletion queue. A purge waits for
// any transaction copying this row, and includes incomplete uploads in cleanup.
export async function queueObjectDeletes(
  tx: Transaction,
  tenant: string,
  sid: string,
) {
  const rows = await tx.rows(
    "SELECT artifact_id,body FROM agentrt_artifacts WHERE tenant=? AND sid=?" +
      (tx.pg ? " FOR UPDATE" : ""),
    tenant,
    sid,
  );
  for (const row of rows)
    if (tx.objects || row.body.startsWith("@")) {
      await tx.exec(
        "INSERT INTO agentrt_gc(object_key) VALUES(?) ON CONFLICT DO NOTHING",
        objectKey(tenant, row.artifact_id),
      );
    }
}

// Commit the bytes in the normal session transaction. Offload outside the user's
// request, then switch the pointer only after checking the object contents.
export async function moveObject(db: Database, store: ObjectStore) {
  return db.transact(async (tx) => {
    const lock = tx.pg ? " FOR UPDATE SKIP LOCKED" : "";
    const gc = await tx.one("SELECT object_key FROM agentrt_gc LIMIT 1" + lock);
    if (gc) {
      await store.remove(gc.object_key);
      await tx.exec("DELETE FROM agentrt_gc WHERE object_key=?", gc.object_key);
      return true;
    }
    const row = await tx.one(
      "SELECT tenant,sid,artifact_id,metadata,body FROM agentrt_artifacts WHERE body NOT LIKE '@%' ORDER BY created LIMIT 1" +
        lock,
    );
    if (!row) return false;
    const key = objectKey(row.tenant, row.artifact_id);
    const data = Buffer.from(row.body, "base64");
    await store.put(key, data);
    if (
      createHash("sha256")
        .update(await store.read(key))
        .digest("hex") !== JSON.parse(row.metadata).sha256
    )
      throw Error("Object verification failed");
    await tx.exec(
      "UPDATE agentrt_artifacts SET body=? WHERE tenant=? AND sid=? AND artifact_id=?",
      "@" + key,
      row.tenant,
      row.sid,
      row.artifact_id,
    );
    return true;
  });
}
