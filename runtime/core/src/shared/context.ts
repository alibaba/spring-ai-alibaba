import {
  id,
  type Data,
  type Definition,
  type Work,
  type Principal,
  type Role,
  type EventRecord,
} from "@agentrt/protocol";
import {
  uuid,
  hash,
  conflict,
  allow,
  found,
  type Thread,
  type Session,
} from "./records.js";
import { cursor } from "./cursors.js";
import type { Transaction } from "@agentrt/storage";

// Installed at the composition root. A device can return a model decision,
// never a replacement for the service's checkpoint or its authorization.
export interface DeviceAdapter {
  version: string;
  validate(checkpoint: Data, definition: Definition): void;
  project(work: Work): Work;
  accept(work: Work, change: Data): Data;
}
// The host wires the session projection into the same transaction as the execution.
export interface ExecutionMark {
  type: string;
  at: number;
  traceparent: string;
  turnId: string;
  runId?: string;
  instanceId?: string;
  executionId?: string;
  elapsedMs?: number;
  queueMs?: number;
  deliveryMs?: number;
}
export interface RuntimeTransaction extends Transaction {
  traceparent?: string;
  marks?: ExecutionMark[];
  deviceAdapters?: ReadonlyMap<string, DeviceAdapter>;
  leaseMs?: number;
  dispatch?: { harness: string; target: string };
  changedSession?: { tenant: string; sid: string };
  project(context: Context, event: EventRecord): Promise<void>;
}
export class Context {
  readonly tenant: string;
  constructor(
    public tx: RuntimeTransaction,
    public actor: Principal,
    public sid: string,
    public session: Session,
    public seq: number,
    public floor: number,
    public role: Role,
  ) {
    this.tenant = actor.tenant;
  }
  get now() {
    return this.tx.now;
  }
  get sk(): [string, string] {
    return [this.tenant, this.sid];
  }
  static async open(tx: RuntimeTransaction, actor: Principal, sid: string) {
    const row = found(
      await tx.one(
        "SELECT * FROM agentrt_sessions WHERE tenant=? AND sid=?" +
          (tx.pg && !tx.readOnly ? " FOR UPDATE" : ""),
        actor.tenant,
        id(sid, "sessionId"),
      ),
    );
    if (tx.pg && !tx.readOnly)
      tx.now = Number(
        (
          await tx.one(
            "SELECT floor(extract(epoch from clock_timestamp()) * 1000)::bigint AS ms",
          )
        ).ms,
      );
    let role: Role = "owner";
    if (actor.kind === "user") {
      const member = found(
        await tx.one(
          "SELECT role FROM agentrt_members WHERE tenant=? AND sid=? AND subject=?",
          actor.tenant,
          sid,
          actor.subject,
        ),
      );
      role = member.role;
    }
    const session: Session = JSON.parse(row.payload);
    if (actor.kind === "user")
      allow(Boolean(session.grant) === Boolean(actor.platform));
    return new Context(
      tx,
      actor,
      sid,
      session,
      Number(row.seq),
      Number(row.floor_seq),
      role,
    );
  }
  permit() {
    const grant = this.session.grant;
    if (!grant) return "active";
    if (!grant.allowed) return "revoked";
    return grant.until <= this.now ? "expired" : "active";
  }
  async canRun(subject: string) {
    return !!(await this.tx.one(
      `SELECT 1 FROM agentrt_members m WHERE tenant=? AND sid=? AND subject=? AND role IN ('owner','editor')
    AND NOT EXISTS(SELECT 1 FROM agentrt_restrictions r WHERE r.tenant=m.tenant AND r.subject=m.subject AND r.disabled=1)`,
      ...this.sk,
      subject,
    ));
  }
  async diagnosticEvents(turnId: string, after: number) {
    const rows = await this.tx.rows(
      "SELECT payload FROM agentrt_events WHERE tenant=? AND sid=? AND turn_id=? AND seq>? ORDER BY seq LIMIT 101",
      ...this.sk,
      turnId,
      after,
    );
    // Never return arbitrary event data, model input, content, or tool arguments.
    const events = rows.slice(0, 100).map((row) => {
      const { seq, at, type, data } = JSON.parse(row.payload);
      const {
        runId,
        executionId,
        epoch,
        attempt,
        dispatchId,
        phase,
        queueMs,
        deliveryMs,
      } = data;
      return {
        seq,
        at,
        type,
        runId,
        executionId,
        epoch,
        queueMs,
        deliveryMs,
        attempt: typeof attempt === "number" ? attempt : undefined,
        dispatchId,
        phase,
      };
    });
    return {
      events,
      next: rows.length > 100 ? Number(events.at(-1)!.seq) : undefined,
    };
  }
  async event(
    type: string,
    data: Data = {},
    t?: {
      turnId: string;
      threadId: string;
      traceparent?: string;
      createdAt?: number;
      runId?: string;
      instanceId?: string;
    },
    threadId = t?.threadId,
  ) {
    this.tx.changedSession = { tenant: this.tenant, sid: this.sid };
    const seq = ++this.seq;
    if (t?.traceparent && /^(turn|tool|model|control)\./.test(type)) {
      this.tx.marks?.push({
        type,
        at: this.now,
        turnId: t.turnId,
        traceparent: t.traceparent,
        runId: t.runId,
        instanceId: t.instanceId,
        queueMs: data.queueMs,
        deliveryMs: data.deliveryMs,
        executionId:
          typeof data.executionId === "string" ? data.executionId : undefined,
        elapsedMs:
          t.createdAt !== undefined
            ? Math.max(0, this.now - t.createdAt)
            : undefined,
      });
    }
    const event: EventRecord = {
      seq: String(seq),
      cursor: cursor(this.tenant, this.sid, seq),
      sessionId: this.sid,
      at: this.now,
      type,
      data,
      turnId: t?.turnId,
      threadId,
    };
    await this.tx.exec(
      "INSERT INTO agentrt_events(tenant,sid,seq,tid,turn_id,payload) VALUES(?,?,?,?,?,?)",
      ...this.sk,
      seq,
      threadId ?? null,
      t?.turnId ?? null,
      JSON.stringify(event),
    );
    await this.tx.exec(
      "UPDATE agentrt_sessions SET seq=?,payload=? WHERE tenant=? AND sid=?",
      seq,
      JSON.stringify(this.session),
      ...this.sk,
    );
    await this.tx.project(this, event);
    if (
      this.tx.emitHints &&
      [
        "turn.accepted",
        "model.retry",
        "tool.retry",
        "model.scheduled",
        "turn.waiting",
        "turn.resumed",
        "turn.awakened",
        "tool.dispatched",
        "turn.state",
        "turn.succeeded",
        "turn.failed",
        "turn.canceled",
        "approval.requested",
      ].includes(type)
    ) {
      const messageId = uuid();
      const hint = {
        messageId,
        sessionId: this.sid,
        threadId,
        turnId: t?.turnId,
        type,
        seq: event.seq,
        generation: seq,
        executionId: data.executionId,
      };
      await this.tx.exec(
        "INSERT INTO agentrt_outbox(tenant,sid,message_id,available,body) VALUES(?,?,?,?,?)",
        ...this.sk,
        messageId,
        data.wakeAt ?? data.retryAt ?? this.now,
        JSON.stringify(hint),
      );
    }
    return event;
  }
  async once<T extends Data>(
    scope: string,
    rid: string,
    data: Data,
    action: () => Promise<T>,
  ): Promise<T> {
    id(rid, "requestId");
    const digest = hash(data);
    const old = await this.tx.one(
      "SELECT * FROM agentrt_receipts WHERE tenant=? AND sid=? AND scope=? AND rid=?",
      ...this.sk,
      scope,
      rid,
    );
    if (old) {
      conflict(
        old.subject === this.actor.subject && old.digest === digest,
        "request ID already bound",
      );
      return JSON.parse(old.response);
    }
    const result = await action();
    await this.tx.exec(
      "INSERT INTO agentrt_receipts(tenant,sid,scope,rid,subject,digest,response) VALUES(?,?,?,?,?,?,?)",
      ...this.sk,
      scope,
      rid,
      this.actor.subject,
      digest,
      JSON.stringify(result),
    );
    return result;
  }
  async thread(tid: string): Promise<Thread> {
    return JSON.parse(
      found(
        await this.tx.one(
          "SELECT payload FROM agentrt_threads WHERE tenant=? AND sid=? AND tid=?",
          ...this.sk,
          id(tid),
        ),
      ).payload,
    );
  }
  async saveThread(th: Thread, create = false) {
    if (create)
      conflict(
        await this.tx.exec(
          "INSERT INTO agentrt_threads(tenant,sid,tid,payload) VALUES(?,?,?,?) ON CONFLICT DO NOTHING",
          ...this.sk,
          th.threadId,
          JSON.stringify(th),
        ),
        "thread already exists",
      );
    else
      await this.tx.exec(
        "UPDATE agentrt_threads SET payload=? WHERE tenant=? AND sid=? AND tid=?",
        JSON.stringify(th),
        ...this.sk,
        th.threadId,
      );
  }
}
