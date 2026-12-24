import { mcp } from "@agentrt/mcp";
import { randomUUID } from "node:crypto";
import { setTimeout as sleep } from "node:timers/promises";
import type { DurableRuntime } from "@agentrt/core";
import { id, parseStrict, type Data, type Principal } from "@agentrt/protocol";
export interface ConnectorConfig {
  tenant: string;
  target: string;
  url: string;
  mcp?: Record<string, { start: string; query?: string; cancel?: string }>;
  authEnv?: string;
  timeout?: number;
  concurrency?: number;
}
export class JobConnector {
  private actor: Principal;
  constructor(
    private runtime: DurableRuntime,
    private config: ConnectorConfig,
  ) {
    const { target, tenant, url } = config;
    this.actor = {
      tenant: id(tenant),
      target: id(target),
      subject: randomUUID(),
      kind: "connector",
    };
    const address = new URL(url);
    if (
      !["http:", "https:"].includes(address.protocol) ||
      address.username ||
      address.password ||
      address.search ||
      address.hash
    )
      throw Error("invalid connector endpoint");
  }
  async run(signal: AbortSignal) {
    await Promise.all(
      Array.from({ length: this.config.concurrency ?? 2 }, async () => {
        while (!signal.aborted) {
          try {
            const { job } = await this.runtime.call(
              this.actor,
              "execution",
              "claim",
              {},
            );
            if (job) {
              await this.execute(job, signal);
              continue;
            }
          } catch (e) {
            console.error(
              "connector iteration",
              e instanceof Error ? e.name : "failed",
            );
          }
          await sleep(250, null, { signal }).catch(() => {});
        }
      }),
    );
  }
  private async request(job: Data, method: string, signal: AbortSignal) {
    const start = method === "POST";
    const headers: Record<string, string> = {
      "Content-Type": "application/json",
      "Idempotency-Key": job.executionId,
    };
    if (job.binding.credentialRef)
      throw Error("private credential references are unsupported");
    if (this.config.authEnv) {
      const token = process.env[this.config.authEnv];
      if (!token) throw Error("missing credential");
      headers.authorization = "Bearer " + token;
    }
    const url =
      this.config.url.replace(/\/$/, "") +
      (start ? "" : "/" + encodeURIComponent(job.executionId));
    const response = await fetch(url, {
      method,
      headers,
      redirect: "error",
      signal: AbortSignal.any([
        signal,
        AbortSignal.timeout(this.config.timeout ?? 10000),
      ]),
      body: start
        ? JSON.stringify({
            name: job.name,
            args: job.args,
            executionId: job.executionId,
            ...(job.binding.completionSubject && { sessionId: job.sessionId }),
          })
        : undefined,
    });
    if (response.status === 404 && !start) return null;
    if (!response.ok) throw Error("provider HTTP " + response.status);
    const raw = await response.text();
    if (raw.length > 1024 * 1024) throw Error("oversized provider result");
    const record = parseStrict(raw);
    if (
      record.executionId !== job.executionId ||
      !["running", "succeeded", "failed", "canceled"].includes(record.status)
    )
      throw Error("unverified provider response");
    return record;
  }
  private async invokeMcp(job: Data, signal: AbortSignal) {
    const map = this.config.mcp!;
    if (!Object.hasOwn(map, job.name) || job.binding.credentialRef)
      return { status: "failed", result: { error: "MCP binding unavailable" } };
    const binding = map[job.name];
    const service = mcp({
      ...binding,
      url: this.config.url,
      authEnv: this.config.authEnv,
    });
    const op = {
      job: job as {
        name: string;
        args: Data;
        binding: { schema: Data };
        executionId: string;
        handle?: string;
      },
      signal: AbortSignal.any([
        signal,
        AbortSignal.timeout(this.config.timeout ?? 60000),
      ]),
    };
    if (job.action === "start") return service.run(op);
    if (job.action === "cancel" && service.cancel) return service.cancel(op);
    if (job.action === "recover" && service.recover) return service.recover(op);
    return {
      status: "unknown",
      reason: "MCP provider has no verified lookup for this operation",
    };
  }
  private async execute(job: Data, shutdown: AbortSignal) {
    const lease = new AbortController();
    const signal = AbortSignal.any([lease.signal, shutdown]);
    const { sessionId, executionId, iteration } = job;
    const key = { sessionId, executionId, iteration };
    const beat = setInterval(
      () =>
        this.runtime
          .call(this.actor, "execution", "renew", key)
          .then((r) => {
            if (r.cancel && job.action !== "cancel") lease.abort();
          })
          .catch(() => lease.abort()),
      this.runtime.lease / 3,
    );
    try {
      let observation: Data | null = null;
      try {
        observation = this.config.mcp
          ? await this.invokeMcp(job, signal)
          : await this.request(
              job,
              job.action === "cancel"
                ? "DELETE"
                : job.action === "start"
                  ? "POST"
                  : "GET",
              signal,
            );
        if (
          !this.config.mcp &&
          !observation &&
          job.action === "recover" &&
          job.binding.idempotent &&
          !job.handle
        ) {
          const permission = await this.runtime.call(
            this.actor,
            "execution",
            "renew",
            { ...key, admit: true },
          );
          signal.throwIfAborted();
          if (permission.admission === "allowed")
            observation = await this.request(job, "POST", signal);
          else if (permission.admission === "deferred" || permission.cancel)
            return;
          else
            observation = {
              status: "unknown",
              reason: "Restart permission denied",
            };
        }
      } catch {
        /* Lost replies must be followed by a lookup with the original identity. */
      }
      if (signal.aborted) return;
      observation ??= { status: "unavailable" };
      const { status, result, reason, handle, retryAfter } = observation;
      await this.runtime.call(this.actor, "execution", "observe", {
        ...key,
        status,
        result,
        reason,
        handle,
        retryAfter,
        receiptId: randomUUID(),
      });
    } finally {
      clearInterval(beat);
    }
  }
}
