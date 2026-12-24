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
  wake?: (hint: string) => void,
) {
  if (!url?.startsWith("postgres") || (!secret && !wake)) return;
  if (secret && secret.length < 32)
    throw Error("Preview key must contain at least 32 characters");
  const key = secret ? createHash("sha256").update(secret).digest() : undefined;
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
          if (notification.channel === "agentrt_wake") {
            if (notification.payload) wake?.(notification.payload);
            return;
          }
          if (!key) return;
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
        if (key) await client.query("LISTEN agentrt_preview");
        if (wake) await client.query("LISTEN agentrt_wake");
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
  // At most one in-flight NOTIFY. Coalesce repeated wakes and shed previews
  // before database pressure turns a best-effort hint into an unbounded queue.
  const wakes = new Set<string>();
  const previews: string[] = [];
  let sending = false;
  const send = async () => {
    if (sending) return;
    sending = true;
    try {
      while (
        active &&
        !stop.signal.aborted &&
        (wakes.size || previews.length)
      ) {
        const entry = wakes.values().next().value;
        if (entry) wakes.delete(entry);
        await active.query("SELECT pg_notify($1,$2)", [
          entry ? "agentrt_wake" : "agentrt_preview",
          entry ?? previews.shift(),
        ]);
      }
    } catch {
      wakes.clear();
      previews.length = 0;
    } finally {
      sending = false;
    }
  };
  void listen();
  return {
    get connected() {
      return !!active;
    },
    publishWake(hint: string) {
      if (!active || wakes.size >= 1024) return;
      wakes.add(hint);
      void send();
    },
    publish(raw: string) {
      if (
        !key ||
        !active ||
        previews.length >= 128 ||
        Buffer.byteLength(raw) > 5500
      )
        return;
      const nonce = randomBytes(12),
        cipher = createCipheriv("aes-256-gcm", key, nonce);
      const data = Buffer.concat([cipher.update(raw), cipher.final()]);
      const payload = Buffer.concat([
        nonce,
        cipher.getAuthTag(),
        data,
      ]).toString("base64");
      previews.push(payload);
      void send();
    },
    close() {
      stop.abort();
      void active?.end().catch(() => {});
    },
  };
}
