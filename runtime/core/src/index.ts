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
import type { RuntimeTransaction } from "./shared/context.js";

export type { DeviceAdapter } from "./shared/context.js";
export class DurableRuntime {
  readonly deviceAdapters = new Map<
    string,
    import("./shared/context.js").DeviceAdapter
  >();
  readonly notifications = new Set<(tenant: string, sid: string) => void>();
  readonly definitions: Map<string, Definition>;
  constructor(
    readonly db: Database,
    defs: Definition[] = [],
    readonly lease = 15000,
    readonly emitHints = false,
    readonly objects?: ObjectStore,
  ) {
    integer(lease, 1000, 300000);
    this.definitions = new Map(
      defs.map((def) => [def.id, validateDefinition(structuredClone(def))]),
    );
  }
  async call(
    p: Principal,
    group: ApiGroup,
    op: string,
    data: Data = {},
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
        objects: this.objects,
        deviceAdapters: this.deviceAdapters,
        leaseMs: this.lease,
        emitHints: this.emitHints,
        project: projectMessage,
      });
      return run(context);
    }, readOnly);
    const changed = context?.changedSession;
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
