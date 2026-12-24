import {
  check,
  id,
  integer,
  obj,
  operations,
  type ApiGroup,
  type Data,
  type Definition,
  type Principal,
} from "@agentrt/protocol";
import type { Database, ObjectStore } from "@agentrt/storage";
import { retention } from "./retention.js";
import { validateDefinition } from "./shared/definition.js";
import { session, projectMessage } from "./session/index.js";
import { worker, hands, admin, expireNext } from "./execution/index.js";
import type { ExecutionMark, RuntimeTransaction } from "./shared/context.js";

export type { DeviceAdapter, ExecutionMark } from "./shared/context.js";
export class DurableRuntime {
  readonly deviceAdapters = new Map<
    string,
    import("./shared/context.js").DeviceAdapter
  >();
  readonly observers = new Set<(tenant: string, mark: ExecutionMark) => void>();
  readonly notifications = new Set<(tenant: string, sid: string) => void>();
  readonly definitions: Map<string, Definition>;
  constructor(
    readonly db: Database,
    defs: Definition[] = [],
    readonly lease = 15000,
    readonly emitHints = false,
    readonly objects?: ObjectStore,
    readonly dispatch?: RuntimeTransaction["dispatch"],
  ) {
    integer(lease, 1000, 300000);
    this.definitions = new Map(
      defs.map((def) => [def.id, validateDefinition(structuredClone(def))]),
    );
  }
  // All readers in a tail batch see the same repeatable-read snapshot.
  // Session events are role-neutral. Snapshots and approvals are never shared.
  async streamPage(readers: Principal[], data: Data) {
    const first = readers[0];
    const sid = id(data.sessionId);
    for (const p of readers) {
      id(p.tenant);
      id(p.subject);
      check(
        (p.kind === "user" || p.kind === "admin") &&
          p.tenant === first.tenant &&
          p.kind === first.kind &&
          !!p.platform === !!first.platform &&
          (!p.platform ||
            (p.platform.sessionId === sid &&
              p.platform.operation === "events")),
        "Invalid stream scope",
        "FORBIDDEN",
        403,
      );
    }
    return this.transaction(async (tx) => {
      const subjects = [...new Set(readers.map((p) => p.subject))];
      const allowed = new Set<string>();
      if (first.kind === "user" && subjects.length > 1) {
        for (let start = 0; start < subjects.length; start += 400) {
          const chunk = subjects.slice(start, start + 400);
          const members = await tx.rows(
            `SELECT subject FROM agentrt_members WHERE tenant=? AND sid=? AND subject IN (${chunk.map(() => "?").join(",")})`,
            first.tenant,
            sid,
            ...chunk,
          );
          for (const row of members) allowed.add(row.subject);
        }
      } else for (const subject of subjects) allowed.add(subject);
      const actor = readers.find((r) => allowed.has(r.subject));
      if (!actor) return { allowed, page: undefined };
      // The regular Session path still checks membership, platform grants,
      // cursor lineage, retention and the high watermark.
      const page = await session(tx, actor, "events", data, this.definitions);
      return { allowed, page };
    }, true);
  }
  async call(
    p: Principal,
    group: ApiGroup,
    op: string,
    data: Data = {},
    traceparent?: string,
  ): Promise<Data> {
    id(p.tenant);
    id(p.subject);
    if (p.platform)
      check(
        group === "session" &&
          op === p.platform.operation &&
          data.sessionId === p.platform.sessionId,
        "delegation scope differs",
        "FORBIDDEN",
        403,
      );
    obj(data);
    check(
      Object.hasOwn(operations, group) &&
        (operations[group] as readonly string[]).includes(op),
      "unknown method",
      "NOT_FOUND",
      404,
    );
    const readOnly =
      group === "session" &&
      [
        "list",
        "snapshot",
        "get",
        "usage",
        "turn",
        "runs",
        "jobs",
        "receipt",
        "pending",
        "authorizeTool",
        "graph",
        "members",
        "events",
        "history",
        "checkpoints",
        "artifacts",
        "download",
      ].includes(op);
    return this.transaction((tx) => {
      if (
        group === "session" &&
        traceparent &&
        /^00-(?!0{32}-)[0-9a-f]{32}-(?!0{16}-)[0-9a-f]{16}-0[01]$/.test(
          traceparent,
        )
      )
        tx.traceparent = traceparent;
      switch (group) {
        case "session":
          return session(tx, p, op, data, this.definitions);
        case "worker":
          return worker(tx, p, op, data, this.lease);
        case "execution":
          return hands(tx, p, op, data, this.lease);
        case "admin":
          if (op === "expire" || op === "purge")
            return retention(tx, p, op, data);
          return admin(tx, p, op, data);
      }
    }, readOnly);
  }
  private async transaction<T>(
    run: (tx: RuntimeTransaction) => Promise<T>,
    readOnly = false,
  ) {
    let context: RuntimeTransaction | undefined;
    const result = await this.db.transact((tx) => {
      context = Object.assign(tx, {
        marks: this.observers.size ? [] : undefined,
        objects: this.objects,
        deviceAdapters: this.deviceAdapters,
        leaseMs: this.lease,
        emitHints: this.emitHints,
        dispatch: this.dispatch,
        project: projectMessage,
      });
      return run(context);
    }, readOnly);
    const changed = context?.changedSession;
    // Observers only see committed events. A broken collector cannot fail a Turn.
    if (changed && context?.marks)
      for (const mark of context.marks)
        for (const observe of this.observers) {
          try {
            observe(changed.tenant, mark);
          } catch {
            /* telemetry is best effort */
          }
        }
    if (changed)
      for (const notify of this.notifications)
        notify(changed.tenant, changed.sid);
    return result;
  }
  async expireDue() {
    for (let count = 0; count < 50; count++)
      if (!(await this.transaction(expireNext))) return;
  }
  close() {
    return this.db.close();
  }
}
