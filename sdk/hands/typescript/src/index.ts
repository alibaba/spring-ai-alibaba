import { DatabaseSync } from "node:sqlite";
import { createHash, randomUUID } from "node:crypto";
import {
  Transport,
  canonical,
  delay,
  Fault,
  type Binding,
  type Data,
  type Token,
} from "@agentrt/runtime-sdk";

export interface Job {
  sessionId: string;
  turnId: string;
  executionId: string;
  iteration: number;
  handle?: string;
  binding: Binding;
  target: string;
  action: "start" | "recover" | "cancel";
  offset?: number;
  subject: string;
  name: string;
  args: Data;
}
export type Report = {
  status: "succeeded" | "failed" | "running" | "unknown" | "canceled";
  result?: unknown;
  handle?: string;
  retryAfter?: number;
  reason?: string;
};
export type Operation = {
  signal: AbortSignal;
  job: Job;
  output: (chunk: string) => Promise<void>;
  stage: <T>(
    name: string,
    input: Data,
    run: (operationId: string) => Promise<T>,
    recover?: (operationId: string) => Promise<T>,
  ) => Promise<T>;
};
export type Tool = {
  run: (context: Operation) => Promise<Report>;
  recover?: (context: Operation) => Promise<Report>;
  cancel?: (context: Operation) => Promise<Report>;
  safeToRepeat?: boolean;
  staged?: boolean;
};
export interface Options {
  endpoint: string;
  token: Token;
  database: string;
  workspace: string;
  manifest?: string;
  tools: Record<string, Tool>;
  concurrency?: number;
  authorize?: (job: Job) => boolean | Promise<boolean>;
}
const unknown = (reason: string): Report => ({ status: "unknown", reason });

/** Local intent and result outbox survive network failures. A missing result does
 * not establish that the operation was never started. */
export class HandsWorker {
  readonly store: DatabaseSync;
  readonly client: Transport;
  constructor(private options: Options) {
    this.client = new Transport(options.endpoint, options.token);
    this.store = new DatabaseSync(options.database);
    this.store.exec(`PRAGMA journal_mode=WAL; PRAGMA synchronous=FULL;
    CREATE TABLE IF NOT EXISTS operations(eid TEXT PRIMARY KEY,digest TEXT NOT NULL,report TEXT,confirmed INTEGER NOT NULL DEFAULT 0)`);
  }
  async run(signal: AbortSignal) {
    const ping = () =>
      this.client.rpc(
        "execution",
        "heartbeat",
        {
          workspace: this.options.workspace,
          manifest: this.options.manifest,
          tools: Object.keys(this.options.tools),
        },
        signal,
      );
    const { leaseMs } = await ping();
    const interval = setInterval(() => {
      void ping().catch(() => {});
    }, leaseMs);
    try {
      await Promise.all(
        Array.from({ length: this.options.concurrency ?? 2 }, async () => {
          while (!signal.aborted) {
            try {
              const { job } = await this.client.rpc(
                "execution",
                "claim",
                { waitMs: 10000 },
                signal,
              );
              if (job) await this.execute(job, leaseMs, signal);
            } catch (err) {
              if (signal.aborted) return;
              if (err instanceof Fault && [401, 403].includes(err.status))
                throw err;
              console.error(
                "Hands connection",
                err instanceof Fault ? err.code : "interrupted",
              );
              await delay(750, signal).catch(() => {});
            }
          }
        }),
      );
    } finally {
      clearInterval(interval);
    }
  }
  close() {
    this.store.close();
  }
  private async execute(job: Job, leaseMs: number, signal: AbortSignal) {
    const { sessionId, executionId: eid, iteration } = job;
    const key = { sessionId, executionId: eid, iteration };
    const hash = createHash("sha256")
      .update(
        canonical([
          this.options.endpoint,
          job.target,
          sessionId,
          job.subject,
          job.binding,
          job.args,
        ]),
      )
      .digest("hex");
    const old = this.store
      .prepare("SELECT * FROM operations WHERE eid=?")
      .get(eid) as { digest: string; report?: string } | undefined;
    const push = async (report: Report | { status: "unavailable" }) => {
      const cmd = { ...report, ...key, receiptId: randomUUID() };
      try {
        await this.client.rpc("execution", "observe", cmd, signal);
      } catch (err) {
        if (err instanceof Fault) throw err;
        await this.client.rpc("execution", "observe", cmd, signal);
      }
      this.store
        .prepare("UPDATE operations SET confirmed=1 WHERE eid=? AND digest=?")
        .run(eid, hash);
    };
    if (old && old.digest !== hash) return push(unknown("binding mismatch"));
    if (old?.report) {
      const report = JSON.parse(old.report);
      if (report.status !== "running" && report.status !== "unavailable")
        return push(report);
      if (!job.handle) job.handle = report.handle;
    }
    if (!old)
      this.store
        .prepare("INSERT INTO operations(eid,digest) VALUES(?,?)")
        .run(eid, hash);
    if (
      (job.binding.workspace &&
        job.binding.workspace !== this.options.workspace) ||
      (job.binding.manifest &&
        job.binding.manifest !== this.options.manifest) ||
      !Object.hasOwn(this.options.tools, job.name) ||
      (this.options.authorize && !(await this.options.authorize(job)))
    ) {
      return push(
        job.action === "start"
          ? { status: "failed", result: "Device policy denied" }
          : unknown("Device policy changed"),
      );
    }
    const tool = this.options.tools[job.name];
    const abort = new AbortController();
    const stopped = AbortSignal.any([signal, abort.signal]);
    let offset = job.offset ?? 0;
    const output = async (chunk: string) => {
      if (!chunk) return;
      const res = await this.client.rpc(
        "execution",
        "output",
        { ...key, offset, chunk, receiptId: randomUUID() },
        stopped,
      );
      offset = res.offset;
    };
    const renew = setInterval(
      () =>
        this.client
          .rpc("execution", "renew", key, stopped)
          .then((d) => {
            if (d.cancel && job.action !== "cancel") abort.abort();
          })
          .catch(() => abort.abort()),
      leaseMs / 3,
    );
    let report: Report | { status: "unavailable" };
    try {
      let index = 0;
      const stage: Operation["stage"] = async (name, input, run, recover) => {
        const step = { ...key, index: index++, name, input };
        const rpc = async (data: Data) => {
          const cmd = { ...step, ...data, receiptId: randomUUID() };
          try {
            return await this.client.rpc("execution", "stage", cmd, stopped);
          } catch (e) {
            if (e instanceof Fault) throw e;
            return this.client.rpc("execution", "stage", cmd, stopped);
          }
        };
        if (
          stopped.aborted ||
          (this.options.authorize && !(await this.options.authorize(job)))
        )
          throw Error("Stage authorization lost");
        const receipt = await rpc({ action: "begin" });
        if (receipt.action === "reuse") return receipt.result;
        const act = receipt.action === "start" ? run : recover;
        if (!act) throw Error("Unverified stage");
        const result = await act(receipt.operationId);
        return (
          await rpc({
            action: "complete",
            operationId: receipt.operationId,
            result,
          })
        ).result;
      };
      const op: Operation = { job, output, signal: stopped, stage };
      if (job.action === "cancel")
        report =
          (await tool.cancel?.(op)) ?? unknown("Cannot verify cancellation");
      else if (job.action === "start" && !old) report = await tool.run(op);
      else if (tool.staged) report = await tool.run(op);
      else if (tool.recover) report = await tool.recover(op);
      else if (job.binding.idempotent && tool.safeToRepeat && !job.handle) {
        const permission = await this.client.rpc(
          "execution",
          "renew",
          { ...key, admit: true },
          stopped,
        );
        if (permission.admission === "deferred" || permission.cancel) return;
        stopped.throwIfAborted();
        report =
          permission.admission === "allowed"
            ? await tool.run(op)
            : unknown("Restart permission denied");
      } else report = unknown("No verified recovery path");
    } catch {
      if (stopped.aborted) return;
      report =
        tool.recover ||
        tool.staged ||
        (job.binding.idempotent && tool.safeToRepeat)
          ? { status: "unavailable" }
          : unknown("Tool result unavailable");
    } finally {
      clearInterval(renew);
    }
    this.store
      .prepare("UPDATE operations SET report=?,confirmed=0 WHERE eid=?")
      .run(JSON.stringify(report), eid);
    await push(report);
  }
}
