import type { DurableRuntime } from "@agentrt/core";
import {
  Fault,
  id,
  integer,
  check,
  type Principal,
  type Data,
} from "@agentrt/protocol";
import type { Observability } from "./observability.js";

type Request = {
  actor: Principal;
  signal: AbortSignal;
  resolve: (page: Data) => void;
  reject: (error: unknown) => void;
};

// A read belongs to one host and one cursor position. Forget it before the
// transaction starts so later joins cannot inherit a stale authorization.
export class EventPages {
  private pending = new Map<string, Request[]>();
  constructor(
    private runtime: DurableRuntime,
    private stats: Observability,
  ) {}
  read(actor: Principal, d: Data, signal: AbortSignal): Promise<Data> {
    signal.throwIfAborted();
    const sessionId = id(d.sessionId);
    const threadId = d.threadId == null ? undefined : id(d.threadId);
    const limit = integer(d.limit ?? 200, 1, 500);
    const cursor = d.cursor ?? undefined;
    check(
      cursor === undefined ||
        (typeof cursor === "string" && cursor.length <= 100),
      "invalid cursor",
    );
    check(
      !actor.platform ||
        (actor.platform.sessionId === sessionId &&
          actor.platform.operation === "events"),
      "delegation scope differs",
      "FORBIDDEN",
      403,
    );
    const key = JSON.stringify([
      actor.tenant,
      actor.kind,
      !!actor.platform,
      sessionId,
      threadId,
      cursor,
      limit,
    ]);
    const data = { sessionId, threadId, cursor, limit };
    return new Promise((resolve, reject) => {
      let requests = this.pending.get(key);
      if (!requests) {
        this.pending.set(key, (requests = []));
        setTimeout(() => void this.flush(key, data), 5);
      }
      requests.push({ actor, signal, resolve, reject });
    });
  }
  private async flush(key: string, data: Data) {
    const batch = this.pending.get(key)!;
    this.pending.delete(key);
    const open = batch.filter((r) => {
      if (!r.signal.aborted) return true;
      r.reject(r.signal.reason);
      return false;
    });
    if (!open.length) return;
    const tenant = open[0].actor.tenant;
    this.stats.count(tenant, "session_readers_total", open.length);
    this.stats.count(tenant, "session_page_reads_total");
    try {
      const { allowed, page } = await this.runtime.streamPage(
        open.map((r) => r.actor),
        data,
      );
      for (const r of open) {
        if (r.signal.aborted) r.reject(r.signal.reason);
        else if (!page || !allowed.has(r.actor.subject))
          r.reject(new Fault("NOT_FOUND", "not found", 404));
        else r.resolve(page);
      }
    } catch (e) {
      for (const r of open) r.reject(e);
    }
  }
}

// An idle session has a single safety timer per host. Hints are lossy. The
// sequence stored in the database is authoritative even after a lost wake.
export class WatchGroup {
  revision = 0;
  users = 0;
  private listeners = new Set<() => void>();
  private timer?: NodeJS.Timeout;
  private preview?: NodeJS.Timeout;
  wake() {
    this.revision++;
    clearTimeout(this.timer);
    this.timer = undefined;
    clearTimeout(this.preview);
    this.preview = undefined;
    for (const notify of this.listeners) notify();
  }
  previewArrived() {
    if (!this.preview) this.preview = setTimeout(() => this.wake(), 50);
  }
  wait(signal: AbortSignal, ms: number) {
    if (signal.aborted) return Promise.resolve();
    return new Promise<void>((resolve) => {
      const done = () => {
        this.listeners.delete(done);
        signal.removeEventListener("abort", done);
        if (!this.listeners.size) {
          clearTimeout(this.timer);
          this.timer = undefined;
        }
        resolve();
      };
      this.listeners.add(done);
      signal.addEventListener("abort", done, { once: true });
      this.timer ??= setTimeout(() => this.wake(), ms);
    });
  }
}

// Serialize a shared event once. No retention beyond the last in-flight reader.
const frames = new WeakMap<Data, string>();
export function frame(event: Data) {
  let value = frames.get(event);
  if (!value) {
    value =
      "id: " +
      event.cursor +
      "\nevent: committed\ndata: " +
      JSON.stringify(event) +
      "\n\n";
    frames.set(event, value);
  }
  return value;
}
