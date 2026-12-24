import { randomBytes } from "node:crypto";
import type { ExecutionMark } from "@agentrt/core";
import type { Data } from "@agentrt/protocol";

const finished = /^turn\.(failed|canceled|succeeded)$/;
const nano = (ms: number) => String(BigInt(ms) * 1000000n);
const ident = () => randomBytes(8).toString("hex");
// Per-replica counters are separate from the shared, tenant-scoped database gauges.
// Exporting is bounded and never on the critical path of a transaction.
export class Observability {
  private totals = new Map<string, Record<string, number>>();
  private queue: { tenant: string; span: Data }[] = [];
  private timer?: NodeJS.Timeout;
  private exporting?: Promise<void>;
  constructor(private endpoint?: string) {
    if (endpoint && !["http:", "https:"].includes(new URL(endpoint).protocol))
      throw Error("Invalid trace collector URL");
  }
  count(tenant: string, name: string, amount = 1) {
    let counters = this.totals.get(tenant);
    if (!counters) this.totals.set(tenant, (counters = {}));
    counters[name] = (counters[name] ?? 0) + amount;
  }
  observe(tenant: string, name: string, ms: number) {
    if (!Number.isFinite(ms)) return;
    this.count(tenant, name + "_seconds_count");
    this.count(tenant, name + "_seconds_sum", Math.max(0, ms) / 1000);
  }
  mark = (tenant: string, m: ExecutionMark) => {
    const { type, at, traceparent } = m;
    const end = finished.test(type);
    if (/^(turn|model|tool|control)\.[a-z_]+$/.test(type))
      this.count(tenant, type.replace(".", "_") + "_total");
    if (m.queueMs !== undefined) this.observe(tenant, "turn_queue", m.queueMs);
    if (m.deliveryMs !== undefined)
      this.observe(tenant, "signal_delivery", m.deliveryMs);
    if (end && m.elapsedMs !== undefined)
      this.observe(tenant, "turn_duration", m.elapsedMs);
    if (!this.endpoint || !traceparent.endsWith("-01")) return;
    if (this.queue.length >= 512) {
      this.count(tenant, "trace_dropped_total");
      return;
    }
    const [, traceId, parentSpanId] = traceparent.split("-");
    const duration = (end ? m.elapsedMs : (m.deliveryMs ?? m.queueMs)) ?? 0;
    const attributes = Object.entries({
      "agent.turn.id": m.turnId,
      "agent.run.id": m.runId,
      "worker.instance": m.instanceId,
      "tool.execution.id": m.executionId,
    })
      .filter(([, v]) => !!v)
      .map(([key, stringValue]) => ({ key, value: { stringValue } }));
    this.queue.push({
      tenant,
      span: {
        name: type,
        traceId,
        parentSpanId,
        spanId: ident(),
        kind: 1,
        startTimeUnixNano: nano(at - duration),
        endTimeUnixNano: nano(at),
        attributes,
        status: { code: type.endsWith(".failed") ? 2 : 1 },
      },
    });
    if (!this.timer && !this.exporting)
      this.timer = setTimeout(() => void this.flush(), 300).unref();
  };
  async flush() {
    clearTimeout(this.timer);
    this.timer = undefined;
    if (this.exporting) return this.exporting;
    this.exporting = (async () => {
      while (this.queue.length) {
        const batch = this.queue.splice(0, 128);
        try {
          const response = await fetch(this.endpoint!, {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            signal: AbortSignal.timeout(2000),
            redirect: "error",
            body: JSON.stringify({
              resourceSpans: [
                {
                  resource: {
                    attributes: [
                      {
                        key: "service.name",
                        value: { stringValue: "agent-runtime" },
                      },
                    ],
                  },
                  scopeSpans: [
                    {
                      scope: { name: "agentrt.execution" },
                      spans: batch.map((x) => x.span),
                    },
                  ],
                },
              ],
            }),
          });
          await response.body?.cancel();
          if (!response.ok) throw Error();
        } catch {
          for (const { tenant } of batch)
            this.count(tenant, "trace_dropped_total");
        }
      }
    })();
    try {
      await this.exporting;
    } finally {
      this.exporting = undefined;
    }
  }
  snapshot(tenant: string, overview: Data, instances: Data[]) {
    const gauges: Record<string, number> = {
      dispatch_due: overview.dispatchDue,
      controls_due: overview.controlsDue,
      dispatch_lag_seconds: overview.dispatchLagMs / 1000,
      turn_overdue: overview.overdue,
      turn_max_delay_seconds: overview.maxDelayMs / 1000,
      model_retries: overview.retries,
      model_tokens: Number(overview.costs.tokens),
      model_cost_micros: Number(overview.costs.cost),
      workers_online: instances.filter((i) => i.online).length,
      workers_draining: instances.filter((i) => i.draining && i.online).length,
      worker_busy: instances.reduce((s, w) => s + w.busy, 0),
      worker_free: instances.reduce((s, w) => s + w.free, 0),
    };
    for (const [group, rows] of [
      ["turns", overview.turns],
      ["tools", overview.tools],
    ] as const)
      for (const row of rows) {
        const key = group + "_" + row.status;
        gauges[key] = (gauges[key] ?? 0) + Number(row.count);
      }
    return { gauges, counters: { ...this.totals.get(tenant) } };
  }
}
