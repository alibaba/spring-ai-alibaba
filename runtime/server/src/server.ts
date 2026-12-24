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
const key = (tenant: string, sid: string) => tenant + "/" + sid;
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
) {
  const streams = new Map<string, Set<(data: Data) => void>>();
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
  const wake = (tenant: string, sid?: string) => {
    generation++;
    sleepers.get(tenant)?.forEach((fn) => fn());
    if (sid) sleepers.get(key(tenant, sid))?.forEach((fn) => fn());
  };
  const origin = randomUUID();
  const live = new PreviewWindow();
  const channel = previewChannel(
    process.env.DATABASE_URL,
    process.env.AGENTRT_PREVIEW_KEY,
    (raw) => {
      const item = JSON.parse(raw);
      if (item.origin === origin) return;
      if (item.sid) {
        wake(item.tenant, item.sid);
        return;
      }
      live.push(item.key, item.preview);
      streams.get(item.key)?.forEach((fn) => fn(item.preview));
    },
  );
  const notify = (tenant: string, sid: string) => {
    wake(tenant, sid);
    channel?.publish(JSON.stringify({ origin, tenant, sid }));
  };
  runtime.notifications.add(notify);
  const metrics = { requests: 0, errors: 0, subscriptions: 0 };
  // Network and embedded workers share long polling, lease checks, context
  // resolution and preview delivery. Never hand out direct access to the DB.
  async function dispatch(
    actor: Principal,
    group: ApiGroup,
    op: string,
    d: Data,
    signal: AbortSignal,
  ): Promise<Data> {
    signal.throwIfAborted();
    const wait = op === "claim" ? integer(d.waitMs ?? 0, 0, 25000) : 0;
    const end = Date.now() + wait;
    do {
      const revision = generation;
      const result = await runtime.call(actor, group, op, d);
      if (
        group === "session" &&
        op === "events" &&
        actor.platform &&
        d.preview === true
      ) {
        Object.assign(
          result,
          live.read(
            key(actor.tenant, d.sessionId),
            d.threadId,
            d.previewPosition,
          ),
        );
      }
      if (group === "admin" && op === "wake" && result.accepted)
        sleepers.get(actor.tenant)?.forEach((wake) => wake());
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
          live.push(k, preview);
          streams.get(k)?.forEach((fn) => fn(preview));
          channel?.publish(JSON.stringify({ origin, key: k, preview }));
        }
      }
      if (!wait || result.work || result.job || Date.now() >= end)
        return result;
      if (revision === generation) await pause(actor.tenant, signal);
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
      if (url.pathname === "/healthz") return send(200, { status: "ok" });
      if (url.pathname === "/readyz") {
        await runtime.db.transact((tx) => tx.one("SELECT 1"));
        return send(200, { status: "ready" });
      }
      const actor = authenticate(req, access);
      if (url.pathname === "/metrics" && actor.kind === "admin")
        return send(200, metrics);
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
        let tick = 0;
        const k = key(actor.tenant, sessionId);
        const set = streams.get(k) ?? new Set();
        let queue: Data[] = [],
          size = 0;
        const preview = (ev: Data) => {
          if (
            !signal.aborted &&
            res.writableLength < 65536 &&
            size < 32768 &&
            (!threadId || ev.threadId === threadId)
          ) {
            queue.push(ev);
            size += ev.text.length + 200;
          }
        };
        try {
          while (!signal.aborted) {
            authenticate(req, access);
            const before = generation;
            const liveActor = authenticate(req, access);
            check(
              liveActor.tenant === actor.tenant &&
                liveActor.subject === actor.subject &&
                liveActor.kind === actor.kind,
              "identity changed",
              "UNAUTHORIZED",
              401,
            );
            const page = await runtime.call(liveActor, "session", "events", {
              sessionId,
              threadId,
              cursor,
              limit: 100,
            });
            if (!res.headersSent) {
              res.writeHead(200, {
                "Content-Type": "text/event-stream",
                "Cache-Control": "no-cache, no-transform",
                "X-Accel-Buffering": "no",
              });
              res.flushHeaders();
              metrics.subscriptions++;
              if (url.searchParams.get("preview") === "true") {
                set.add(preview);
                streams.set(k, set);
              }
            }
            // Recheck membership on each events read before flushing provisional text.
            for (const item of queue) {
              if (res.writableLength > 65536) break;
              res.write(
                "event: preview\ndata: " + JSON.stringify(item) + "\n\n",
              );
            }
            queue = [];
            size = 0;
            for (const ev of page.events)
              await write(
                res,
                "id: " +
                  ev.cursor +
                  "\nevent: committed\ndata: " +
                  JSON.stringify(ev) +
                  "\n\n",
                signal,
              );
            cursor = page.cursor;
            if (page.hasMore) continue;
            if (tick++ % 30 === 0) await write(res, ": heartbeat\n\n", signal);
            if (before === generation) await pause(k, signal, 400);
          }
        } finally {
          if (res.headersSent) metrics.subscriptions--;
          set.delete(preview);
          if (!set.size && streams.get(k) === set) streams.delete(k);
        }
        return;
      }
      check(req.method === "POST", "POST required", "METHOD", 405);
      const d = await read(req, false, actor.platform?.digest);
      const data = await dispatch(actor, group, op, d, signal);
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
        error: { code: fault.code, message: fault.message, trace },
      };
      if (res.headersSent)
        res.end("event: error\ndata: " + JSON.stringify(payload) + "\n\n");
      else send(fault.status, payload);
    }
  });
  server.once("close", () => {
    runtime.notifications.delete(notify);
    channel?.close();
  });
  server.requestTimeout = 30000;
  return Object.assign(server, {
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
          );
          return JSON.parse(JSON.stringify(value)) as T;
        },
      };
    },
  });
}
