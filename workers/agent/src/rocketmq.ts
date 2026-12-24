import { setTimeout as sleep } from "node:timers/promises";
import { rocketmq } from "@agentrt/rocketmq";
import { Transport, type WorkerTransport } from "@agentrt/adapter-sdk";
import { parseStrict, type Data } from "@agentrt/protocol";

export async function brokerTransport(
  url: string,
  token: string,
  shutdown: AbortController,
  harness: string,
  capacity: number,
): Promise<WorkerTransport & { close(): Promise<void> }> {
  const mq = rocketmq(process.env);
  const client = new Transport(url, token);
  const instance = crypto.randomUUID();
  const version =
    harness === "pi" ? (await import("@agentrt/pi")).inspectPi().sdk : "1";
  const profile = {
    instanceId: instance,
    harness,
    version,
    stateVersion: "1",
    capacity,
  };
  let draining = true;
  let updating = false;
  async function heartbeat() {
    if (updating || shutdown.signal.aborted) return;
    updating = true;
    try {
      const state = await client.rpc<Data>(
        "worker",
        "presence",
        profile,
        AbortSignal.any([shutdown.signal, AbortSignal.timeout(4000)]),
      );
      draining = state.draining;
    } catch {
      draining = true;
      if (!shutdown.signal.aborted)
        console.warn("Worker registration deferred");
    } finally {
      updating = false;
    }
  }
  const listeners = new Map<string, (hint: Data) => Promise<void>>();
  let claiming = false;
  // Subscribe before claiming any work. An owner control may arrive between
  // the claim transaction and registration of the local run.
  const owner = await mq.subscribe(
    "turn-owner",
    async (message) => {
      const hint = parseStrict(message.body.toString());
      if (hint.type !== "turn-owner" || hint.instanceId !== instance)
        throw Error("Unexpected owner route");
      const listener = listeners.get(hint.runId);
      if (listener) await listener(hint);
      else if (claiming) throw Error("Claim in flight");
    },
    instance,
  );
  const ready = await mq.ready().catch(async (error) => {
    await owner.close();
    throw error;
  });
  await heartbeat();
  const timer = setInterval(heartbeat, 5000);
  // A broker receive can outlive the process termination grace period.
  // Report offline on SIGTERM, even if the consumer has not closed yet.
  let leaving: Promise<unknown> | undefined;
  function leave() {
    draining = true;
    clearInterval(timer);
    return (leaving ??= client
      .rpc(
        "worker",
        "presence",
        { ...profile, offline: true },
        AbortSignal.timeout(1000),
      )
      .catch(() => {}));
  }
  shutdown.signal.addEventListener("abort", leave, { once: true });
  console.info("Agent subscribed to turn-ready and turn-owner", instance);
  // Serialize claims, not execution. No deliveries are requested at capacity.
  let pending = Promise.resolve();
  return {
    async close() {
      shutdown.signal.removeEventListener("abort", leave);
      await leave();
      await Promise.all([ready.shutdown(), owner.close()]);
    },
    onSignal(work, renew) {
      listeners.set(work.runId, async (hint) => {
        if (
          hint.instanceId === instance &&
          hint.epoch === work.epoch &&
          hint.turnId === work.turnId &&
          hint.sessionId === work.sessionId
        ) {
          await renew();
          const ack = await client.rpc<Data>(
            "worker",
            "confirmSignal",
            {
              sessionId: work.sessionId,
              turnId: work.turnId,
              runId: work.runId,
              epoch: work.epoch,
              instanceId: instance,
              dispatchId: hint.dispatchId,
            },
            shutdown.signal,
          );
          if (ack.received)
            console.info("Received turn-owner", instance, work.runId);
        }
      });
      return () => listeners.delete(work.runId);
    },
    async rpc<T>(
      group: Parameters<Transport["rpc"]>[0],
      op: string,
      data: Data = {},
      signal?: AbortSignal,
    ): Promise<T> {
      if (group !== "worker" || op !== "claim")
        return client.rpc<T>(group, op, data, signal);
      const task = pending.then(async () => {
        shutdown.signal.throwIfAborted();
        if (draining) {
          await sleep(500, undefined, { signal: shutdown.signal });
          return {} as T;
        }
        const [delivery] = await ready.receive(1, 45000);
        if (!delivery) return {} as T;
        shutdown.signal.throwIfAborted();
        const hint = parseStrict(delivery.body.toString());
        claiming = true;
        try {
          if (hint.type !== "turn-ready" || hint.harness !== data.harness)
            throw Error("Unexpected Worker route");
          const result = await client.rpc<T>(
            group,
            op,
            {
              ...data,
              instanceId: instance,
              waitMs: 0,
              dispatchId: hint.dispatchId,
              sessionId: hint.sessionId,
              turnId: hint.turnId,
            },
            signal,
          );
          const state = result as Data;
          if (state.draining || state.unavailable) draining = true;
          // Claims are fenced by dispatchId. A lost broker ACK must not
          // discard a lease that the Runtime already granted.
          await ready
            .ack(delivery)
            .catch(() => console.warn("Ready ACK deferred"));
          return result;
        } finally {
          claiming = false;
        }
      });
      pending = task.then(
        () => {},
        () => {},
      );
      return task;
    },
  };
}
