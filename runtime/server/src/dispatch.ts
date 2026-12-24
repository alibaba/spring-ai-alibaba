import { Observability } from "./observability.js";
import { createDecipheriv, createHash } from "node:crypto";
import { setTimeout as sleep } from "node:timers/promises";
import type { DurableRuntime } from "@agentrt/core";
import {
  Fault,
  parseStrict,
  type Data,
  type Principal,
} from "@agentrt/protocol";
import { rocketmq } from "@agentrt/rocketmq";
import type { Access } from "./auth.js";

type Poll = (
  actor: Principal,
  signal: AbortSignal,
  limit: number,
) => Promise<Data>;

export function managedDispatch(
  runtime: DurableRuntime,
  access: Access,
  env: NodeJS.ProcessEnv,
  stats = new Observability(),
) {
  const mq = rocketmq(env);
  const capacity = Number(env.AGENTRT_DISPATCH_CONCURRENCY ?? 16);
  if (!Number.isInteger(capacity) || capacity < 1 || capacity > 128)
    throw Error("AGENTRT_DISPATCH_CONCURRENCY must be 1..128");
  const hands = () =>
    Object.entries(access.tokens).filter(
      ([, p]) =>
        p.kind === "hands" &&
        p.dispatch === "rocketmq" &&
        p.target === runtime.dispatch!.target,
    );
  const identities = hands();
  if (identities.length !== 1)
    throw Error("Configure one managed Hands identity for this MQ namespace");
  const tenant = identities[0][1].tenant;
  for (const p of Object.values(access.tokens)) {
    if (
      p.dispatch === "rocketmq" &&
      (p.tenant !== tenant ||
        (p.kind === "worker" &&
          (p.harnesses?.length !== 1 ||
            p.harnesses[0] !== runtime.dispatch!.harness)))
    )
      throw Error("Use one tenant and Harness per MQ namespace");
  }
  // Process-local identity only. No relay token or HTTP call to the Runtime.
  const actor: Principal = { kind: "relay", subject: "dispatch", tenant };
  async function observe(body: Buffer, topic: string) {
    // Match HandsMq's AES-GCM envelope. Resolve current credentials on each
    // delivery so a revoked Hands identity cannot commit new results.
    const current = hands();
    if (
      current.length !== 1 ||
      current[0][1].tenant !== tenant ||
      body.length < 28
    )
      throw Error("Invalid Hands delivery");
    const [token, principal] = current[0];
    const key = createHash("sha256")
      .update("agentrt.v1/hands-updates/" + token)
      .digest();
    const decipher = createDecipheriv("aes-256-gcm", key, body.subarray(0, 12));
    decipher.setAuthTag(body.subarray(-16));
    const data = parseStrict(
      Buffer.concat([
        decipher.update(body.subarray(12, -16)),
        decipher.final(),
      ]).toString(),
    );
    if (data.executionId !== topic) throw Error("Wrong execution");
    try {
      const op = data.completion === true ? "complete" : "observe";
      await runtime.call(principal, "execution", op, data);
      stats.count(
        tenant,
        op === "complete" ? "hands_receipts_total" : "hands_observations_total",
      );
      if (op === "complete") console.info("Committed Hands completion");
      console.info("Applied hands-updates", data.status);
    } catch (error) {
      if (
        error instanceof Fault &&
        (error.code === "FENCED" || error.status === 404)
      )
        return;
      throw error;
    }
  }

  async function serve(poll: Poll, signal: AbortSignal) {
    const producer = await mq.producer();
    try {
      const updates = await mq.subscribe("hands-updates", (m) =>
        observe(m.body, m.liteTopic!),
      );
      const sending = new Set<Promise<void>>();
      try {
        console.info("Runtime MQ dispatch ready");
        while (!signal.aborted) {
          if (sending.size >= capacity) await Promise.race(sending);
          const { items } = await poll(actor, signal, capacity - sending.size);
          // Poll leases a batch in the DB. Network I/O stays outside the
          // transaction and each receipt confirms only its own generation.
          for (const { hint, receipt } of items) {
            const start = Date.now();
            if (hint.attempt > 1) stats.count(tenant, "dispatch_retries_total");
            const sent = (async () => {
              signal.throwIfAborted();
              const { type, dispatchId, messageId } = hint;
              let liteTopic: string | undefined;
              switch (type) {
                case "turn-ready":
                  break;
                case "turn-owner":
                  liteTopic = hint.instanceId;
                  break;
                case "hands-commands":
                case "hands-controls":
                  liteTopic = hint.executionId;
                  break;
                default:
                  throw Error("Unexpected dispatch type");
              }
              await producer.send({
                topic: mq.prefix + type,
                liteTopic,
                keys: [dispatchId],
                body: Buffer.from(JSON.stringify(hint)),
              });
              await runtime.call(actor, "admin", "ack", { messageId, receipt });
              stats.count(tenant, "dispatch_sent_total");
              stats.observe(tenant, "dispatch_send", Date.now() - start);
              stats.mark(tenant, {
                type: "dispatch." + type.replace("-", "_"),
                at: Date.now(),
                traceparent: hint.traceparent ?? "",
                turnId: hint.turnId,
                runId: hint.runId,
                instanceId: hint.instanceId,
                executionId: hint.executionId,
              });
              console.info("Published", type);
            })()
              .catch(() => {
                stats.count(tenant, "dispatch_errors_total");
                if (!signal.aborted)
                  console.warn(
                    "Unconfirmed dispatch will retry at receipt expiry",
                  );
              })
              .finally(() => sending.delete(sent));
            sending.add(sent);
          }
        }
      } finally {
        await Promise.allSettled(sending);
        await updates.close();
      }
    } finally {
      await producer.shutdown();
    }
  }

  return async (poll: Poll, signal: AbortSignal) => {
    while (!signal.aborted) {
      try {
        await serve(poll, signal);
      } catch (error) {
        if (signal.aborted) return;
        console.warn(
          "Runtime MQ dispatch restarting",
          error instanceof Error ? error.name : "unknown error",
        );
        await sleep(1000, undefined, { signal }).catch(() => {});
      }
    }
  };
}
