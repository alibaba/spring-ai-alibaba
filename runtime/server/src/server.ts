import { EventPages, WatchGroup, frame } from "./subscriptions.js";
import { Observability } from "./observability.js";
import { dashboard } from "./dashboard.js";
import {
  createServer,
  type IncomingMessage,
  type ServerResponse,
} from "node:http";
import { once } from "node:events";
import { createHash, randomUUID } from "node:crypto";
import { previewChannel, WriterUnavailable } from "@agentrt/storage";
import { DurableRuntime } from "@agentrt/core";
import { PreviewWindow } from "./previews.js";
import { proxyModel, retrieve } from "./proxy.js";
import {
  check,
  parseStrict,
  decode,
  id,
  Fault,
  VERSION,
  integer,
  type Data,
  type ApiGroup,
  type Principal,
} from "@agentrt/protocol";
import { authenticate, type Access } from "./auth.js";

async function read(req: IncomingMessage, raw = false, digest?: string) {
  const parts: Buffer[] = [];
  let length = 0;
  for await (const chunk of req) {
    length += chunk.length;
    check(length <= 4 * 1024 * 1024, "request too large", "TOO_LARGE", 413);
    parts.push(chunk);
  }
  const bytes = Buffer.concat(parts);
  if (digest !== undefined)
    check(
      createHash("sha256").update(bytes).digest("hex") === digest,
      "platform body differs",
      "FORBIDDEN",
      403,
    );
  const text = bytes.toString("utf8");
  return raw ? parseStrict(text) : decode(text);
}
// Only opaque routing keys cross the unprivileged PostgreSQL wake channel.
const key = (tenant: string, sid?: string) =>
  createHash("sha256")
    .update(JSON.stringify([tenant, sid]))
    .digest("hex");
async function write(res: ServerResponse, data: string, signal: AbortSignal) {
  if (signal.aborted) throw signal.reason;
  if (!res.write(data))
    await once(res, "drain", {
      signal: AbortSignal.any([signal, AbortSignal.timeout(15000)]),
    });
}
export function httpHost(
  runtime: DurableRuntime,
  access: Access,
  mode: "all" | "session" | "worker" = "all",
  assets?: ReadonlyMap<string, { mime: string; body: Buffer }>,
  stats = new Observability(),
  env = process.env,
) {
  const pages = new EventPages(runtime, stats);
  const streams = new Map<string, WatchGroup>();
  const onPreview = (k: string, data: Data) => {
    live.push(k, data);
    streams.get(k + ":preview")?.previewArrived();
  };
  const sleepers = new Map<string, Set<() => void>>();
  const pause = (
    tenant: string,
    signal: AbortSignal,
    ms = process.env.AGENTRT_OUTBOX === "true" ? 1500 : 200,
  ) =>
    new Promise<void>((resolve) => {
      const group = sleepers.get(tenant) ?? new Set<() => void>();
      const done = () => {
        clearTimeout(timer);
        group.delete(done);
        signal.removeEventListener("abort", done);
        if (!group.size) sleepers.delete(tenant);
        resolve();
      };
      const timer = setTimeout(done, ms);
      sleepers.set(tenant, group);
      group.add(done);
      signal.addEventListener("abort", done, { once: true });
      if (signal.aborted) done();
    });
  let generation = 0;
  const wake = (tenantKey: string, k: string) => {
    generation++;
    sleepers.get(tenantKey)?.forEach((fn) => fn());
    streams.get(k)?.wake();
    streams.get(k + ":preview")?.wake();
  };
  const origin = randomUUID();
  const live = new PreviewWindow();
  const channel = previewChannel(
    env.DATABASE_URL,
    env.AGENTRT_PREVIEW_KEY,
    (raw) => {
      const item = JSON.parse(raw);
      if (item.origin !== origin && item.preview)
        onPreview(item.key, item.preview);
    },
    (raw) => {
      const [source, tenantKey, k] = raw.split(":");
      if (source !== origin && tenantKey && k) wake(tenantKey, k);
    },
  );
  const notify = (tenant: string, sid: string) => {
    const tenantKey = key(tenant),
      k = key(tenant, sid);
    wake(tenantKey, k);
    channel?.publishWake([origin, tenantKey, k].join(":"));
  };
  runtime.observers.add(stats.mark);
  runtime.notifications.add(notify);
  const metrics = { requests: 0, errors: 0, subscriptions: 0 };
  // A local claim sleeps on commit notifications. A lease expiry or retry
  // deadline can make work runnable without a new commit, so arm one timer.
  async function localDelay(actor: Principal, d: Data, end: number) {
    const delay = await runtime.db.transact(async (tx) => {
      const row = await tx.one(
        `SELECT MIN(t.due) AS due FROM agentrt_turns t
        WHERE t.tenant=? AND t.harness=? AND t.version=? AND t.active=1 AND t.due>?
        AND NOT EXISTS (SELECT 1 FROM agentrt_turns earlier
          WHERE earlier.tenant=t.tenant AND earlier.sid=t.sid AND earlier.tid=t.tid
          AND earlier.active=1 AND earlier.ordinal<t.ordinal)`,
        actor.tenant,
        d.harness,
        d.stateVersion,
        tx.now,
      );
      return row?.due == null ? Infinity : Number(row.due) - tx.now;
    }, true);
    return Math.max(1, Math.min(end - Date.now(), delay));
  }
  async function dispatch(
    actor: Principal,
    group: ApiGroup,
    op: string,
    d: Data,
    signal: AbortSignal,
    local = false,
    traceparent?: string,
  ): Promise<Data> {
    signal.throwIfAborted();
    const relay = group === "admin" && op === "poll";
    const wait = op === "claim" || relay ? integer(d.waitMs ?? 0, 0, 25000) : 0;
    const end = Date.now() + wait;
    do {
      const revision = generation;
      const result =
        group === "session" && op === "events"
          ? await pages.read(actor, d, signal)
          : await runtime.call(actor, group, op, d, traceparent);
      if (
        group === "session" &&
        op === "events" &&
        actor.platform &&
        d.preview === true
      ) {
        return Object.assign(
          {},
          result,
          live.read(
            key(actor.tenant, d.sessionId),
            d.threadId,
            d.previewPosition,
          ),
        );
      }
      if (group === "admin" && op === "wake" && result.accepted)
        sleepers.get(key(actor.tenant))?.forEach((wake) => wake());
      if (group === "worker" && op === "context") {
        check(d.kind === "knowledge", "unsupported context");
        return retrieve(result, actor, access.routes ?? [], signal);
      }
      if (
        (group === "worker" && op === "preview") ||
        (group === "session" &&
          op === "device" &&
          d.channel === "model" &&
          d.method === "preview")
      ) {
        check(
          typeof d.text === "string" && d.text.length <= 16384,
          "invalid preview",
        );
        if (!result.stop) {
          const k = key(actor.tenant, d.sessionId);
          const preview = {
            threadId: d.threadId,
            turnId: d.turnId,
            runId: d.runId,
            text: d.text,
            type: "preview",
            messageId: result.messageId,
            attempt: result.attempt,
            revision: result.revision,
          };
          onPreview(k, preview);
          channel?.publish(JSON.stringify({ origin, key: k, preview }));
        }
      }
      if (
        !wait ||
        result.work ||
        result.job ||
        (relay && result.items.length) ||
        Date.now() >= end
      )
        return result;
      const timeout = local
        ? await localDelay(actor, d, end)
        : relay
          ? Math.max(1, Math.min(end - Date.now(), result.retryAfter ?? 1000))
          : undefined;
      if (revision === generation)
        await pause(key(actor.tenant), signal, timeout);
    } while (!signal.aborted);
    throw signal.reason;
  }
  const server = createServer(async (req, res) => {
    const trace = randomUUID();
    const close = new AbortController();
    res.once("close", () => close.abort());
    const signal = close.signal;
    metrics.requests++;
    const send = (status: number, content: Data) => {
      if (signal.aborted) return;
      res.writeHead(status, {
        "Content-Type": "application/json; charset=utf-8",
        "X-Request-Id": trace,
        "Cache-Control": "no-store",
      });
      res.end(JSON.stringify(content));
    };
    try {
      const url = new URL(req.url!, "http://runtime");
      const asset = req.method === "GET" && assets?.get(url.pathname);
      if (asset) {
        res.writeHead(200, {
          "Content-Type": asset.mime + "; charset=utf-8",
          "Cache-Control": "no-store",
          "X-Content-Type-Options": "nosniff",
          "Referrer-Policy": "no-referrer",
          "Content-Security-Policy":
            "default-src 'self'; base-uri 'none'; frame-ancestors 'none'; object-src 'none'; form-action 'none'",
        });
        res.end(asset.body);
        return;
      }
      if (
        mode !== "session" &&
        url.pathname === "/ops" &&
        req.method === "GET"
      ) {
        const nonce = randomUUID();
        res.writeHead(200, {
          "Content-Type": "text/html; charset=utf-8",
          "Cache-Control": "no-store",
          "Referrer-Policy": "no-referrer",
          "Content-Security-Policy": `default-src 'none'; script-src 'nonce-${nonce}'; style-src 'nonce-${nonce}'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'`,
        });
        res.end(dashboard(nonce));
        return;
      }
      if (url.pathname === "/healthz") return send(200, { status: "ok" });
      if (url.pathname === "/readyz") {
        await runtime.db.transact((tx) => tx.one("SELECT 1"));
        return send(200, { status: "ready" });
      }
      const actor = authenticate(req, access);
      if (url.pathname === "/metrics" && mode !== "session") {
        check(actor.kind === "admin", "admin required", "FORBIDDEN", 403);
        const overview = await runtime.call(actor, "admin", "overview");
        const { instances } = await runtime.call(actor, "admin", "workers");
        const sample = stats.snapshot(actor.tenant, overview, instances);
        if (req.headers.accept?.includes("text/plain")) {
          res.writeHead(200, {
            "Content-Type": "text/plain; version=0.0.4; charset=utf-8",
            "Cache-Control": "no-store",
          });
          res.end(
            Object.entries({ ...sample.gauges, ...sample.counters })
              .map(([k, v]) => `agentrt_${k} ${v}\n`)
              .join(""),
          );
          return;
        }
        return send(200, {
          ...metrics,
          ...sample,
          instances,
          time: overview.time,
        });
      }
      if (
        url.pathname === "/v1/chat/completions" &&
        req.method === "POST" &&
        mode !== "session"
      ) {
        await proxyModel(
          runtime,
          actor,
          access.routes ?? [],
          await read(req, true),
          res,
          signal,
        );
        return;
      }
      const m = /^\/v1\/(session|worker|execution|admin)\/([a-zA-Z]+)$/.exec(
        url.pathname,
      );
      check(m, "unknown path", "NOT_FOUND", 404);
      const group = m[1] as ApiGroup,
        op = m[2];
      check(
        mode === "all" || (mode === "session") === (group === "session"),
        "API disabled",
        "NOT_FOUND",
        404,
      );
      if (group === "session" && op === "watch" && req.method === "GET") {
        const sessionId = id(url.searchParams.get("sessionId"));
        const threadId = url.searchParams.get("threadId") || undefined;
        let cursor =
          req.headers["last-event-id"] ||
          url.searchParams.get("cursor") ||
          undefined;
        const k = key(actor.tenant, sessionId);
        const preview = url.searchParams.get("preview") === "true";
        const streamKey = preview ? k + ":preview" : k;
        const group = streams.get(streamKey) ?? new WatchGroup();
        streams.set(streamKey, group);
        group.users++;
        let position = preview
          ? live.read(k, threadId).previewPosition
          : undefined;
        let heartbeat = 0;
        let opened = false;
        try {
          while (!signal.aborted) {
            const before = group.revision;
            const liveActor = authenticate(req, access);
            check(
              liveActor.tenant === actor.tenant &&
                liveActor.subject === actor.subject &&
                liveActor.kind === actor.kind,
              "identity changed",
              "UNAUTHORIZED",
              401,
            );
            const page = await pages.read(
              liveActor,
              { sessionId, threadId, cursor, limit: 100 },
              signal,
            );
            if (!opened) {
              res.writeHead(200, {
                "Content-Type": "text/event-stream",
                "Cache-Control": "no-cache, no-transform",
                "X-Accel-Buffering": "no",
              });
              res.flushHeaders();
              opened = true;
              metrics.subscriptions++;
            }
            if (preview) {
              const window = live.read(k, threadId, position);
              position = window.previewPosition;
              for (const item of window.previews) {
                if (
                  page.hasMore ||
                  res.writableNeedDrain ||
                  res.writableLength >= 32768
                ) {
                  stats.count(actor.tenant, "session_preview_dropped_total");
                  break;
                }
                if (
                  !res.write(
                    "event: preview\ndata: " + JSON.stringify(item) + "\n\n",
                  )
                )
                  break;
              }
            }
            for (const ev of page.events) await write(res, frame(ev), signal);
            cursor = page.cursor;
            if (page.hasMore) continue;
            if (Date.now() >= heartbeat) {
              await write(res, ": heartbeat\n\n", signal);
              heartbeat = Date.now() + 10000;
            }
            if (before === group.revision)
              await group.wait(signal, channel?.connected ? 2000 : 500);
          }
        } catch (error) {
          if (
            !signal.aborted &&
            error instanceof Error &&
            error.name === "AbortError"
          ) {
            stats.count(actor.tenant, "session_slow_disconnects_total");
            res.destroy();
          } else throw error;
        } finally {
          if (opened) metrics.subscriptions--;
          if (!--group.users) {
            group.wake();
            streams.delete(streamKey);
          }
        }
        return;
      }
      check(req.method === "POST", "POST required", "METHOD", 405);
      const d = await read(req, false, actor.platform?.digest);
      const data = await dispatch(
        actor,
        group,
        op,
        d,
        signal,
        false,
        typeof req.headers.traceparent === "string"
          ? req.headers.traceparent
          : undefined,
      );
      return send(200, { version: VERSION, data });
    } catch (error) {
      if (signal.aborted) return;
      metrics.errors++;
      if (error instanceof WriterUnavailable)
        error = new Fault("UNAVAILABLE", "storage writer unavailable", 503);
      const fault =
        error instanceof Fault
          ? error
          : new Fault("INTERNAL", "internal error", 500);
      if (!(error instanceof Fault))
        console.error(
          trace,
          error instanceof Error ? error.message : "unknown error",
        );
      const payload = {
        version: VERSION,
        ...(res.headersSent && { status: fault.status }),
        error: { code: fault.code, message: fault.message, trace },
      };
      if (res.headersSent)
        res.end("event: error\ndata: " + JSON.stringify(payload) + "\n\n");
      else send(fault.status, payload);
    }
  });
  server.once("close", () => {
    runtime.observers.delete(stats.mark);
    runtime.notifications.delete(notify);
    channel?.close();
  });
  server.requestTimeout = 30000;
  return Object.assign(server, {
    pollDispatch(actor: Principal, signal: AbortSignal, limit: number) {
      return dispatch(actor, "admin", "poll", { waitMs: 5000, limit }, signal);
    },
    workerTransport(token: string) {
      function principal() {
        const actor =
          Object.hasOwn(access.tokens, token) && access.tokens[token];
        check(
          mode !== "session" && actor && actor.kind === "worker",
          "worker credentials required",
          "FORBIDDEN",
          403,
        );
        return actor;
      }
      principal();
      return {
        async rpc<T = Data>(
          group: ApiGroup,
          op: string,
          data: Data = {},
          signal = AbortSignal.timeout(45000),
        ): Promise<T> {
          check(group === "worker", "worker API only", "FORBIDDEN", 403);
          // Preserve the JSON protocol boundary, even for an in-process handler.
          const wire = JSON.stringify({ version: VERSION, data });
          check(
            Buffer.byteLength(wire) <= 4 * 1024 * 1024,
            "request too large",
            "TOO_LARGE",
            413,
          );
          const value = await dispatch(
            principal(),
            group,
            op,
            decode(wire),
            signal,
            true,
          );
          return JSON.parse(JSON.stringify(value)) as T;
        },
      };
    },
  });
}
