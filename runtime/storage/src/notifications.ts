import pg from "pg";
import {
  createCipheriv,
  createDecipheriv,
  createHash,
  randomBytes,
} from "node:crypto";
import { setTimeout as sleep } from "node:timers/promises";

// Best-effort, private preview channel. No execution state or control rides on it.
export function previewChannel(
  url: string | undefined,
  secret: string | undefined,
  receive: (payload: string) => void,
) {
  if (!url?.startsWith("postgres") || !secret) return;
  if (secret.length < 32)
    throw Error("Preview key must contain at least 32 characters");
  const key = createHash("sha256").update(secret).digest();
  const stop = new AbortController();
  let active: pg.Client | undefined;
  const listen = async () => {
    while (!stop.signal.aborted) {
      const client = new pg.Client({
        connectionString: url,
        connectionTimeoutMillis: 5000,
      });
      let closed!: () => void;
      const end = new Promise<void>((resolve) => {
        closed = resolve;
      });
      client.on("error", () => closed());
      client.on("end", () => closed());
      client.on("notification", (notification) => {
        try {
          const data = Buffer.from(notification.payload ?? "", "base64");
          const cipher = createDecipheriv(
            "aes-256-gcm",
            key,
            data.subarray(0, 12),
          );
          cipher.setAuthTag(data.subarray(12, 28));
          receive(
            Buffer.concat([
              cipher.update(data.subarray(28)),
              cipher.final(),
            ]).toString(),
          );
        } catch {
          /* unrelated or malformed broadcasts are ignored */
        }
      });
      try {
        await client.connect();
        await client.query("LISTEN agentrt_preview");
        active = client;
        if (!stop.signal.aborted) await end;
      } catch {
        /* reconnect on the next tick */
      } finally {
        active = undefined;
        await client.end().catch(() => {});
      }
      await sleep(1000, null, { signal: stop.signal }).catch(() => {});
    }
  };
  void listen();
  return {
    publish(raw: string) {
      if (!active || Buffer.byteLength(raw) > 5500) return;
      const nonce = randomBytes(12),
        cipher = createCipheriv("aes-256-gcm", key, nonce);
      const data = Buffer.concat([cipher.update(raw), cipher.final()]);
      const payload = Buffer.concat([
        nonce,
        cipher.getAuthTag(),
        data,
      ]).toString("base64");
      void active
        .query("SELECT pg_notify('agentrt_preview',$1)", [payload])
        .catch(() => {});
    },
    close() {
      stop.abort();
      void active?.end().catch(() => {});
    },
  };
}
