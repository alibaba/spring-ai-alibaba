import {
  Transport,
  Fault,
  delay,
  type Work,
  type Data,
  type Token,
} from "@agentrt/runtime-sdk";
export { Transport };
export * from "./context.js";
export * from "./code.js";
export * from "./program.js";
export type Claim = Work & { locals: Data[]; documents?: Data[] };
export type AgentBinding = {
  readonly agentId: string;
  readonly definitionVersion: string;
  readonly harness: string;
  readonly stateVersion: string;
};
export type Handler = ((
  work: Claim,
  signal: AbortSignal,
  preview: (text: string) => Promise<void>,
) => Promise<Data>) & { readonly binding?: AgentBinding };
export function identity(w: Work) {
  const { sessionId, threadId, turnId, runId, epoch, revision } = w;
  return { sessionId, threadId, turnId, runId, epoch, revision };
}
export type WorkerTransport = Pick<Transport, "rpc"> & {
  onSignal?(work: Claim, check: () => Promise<void>): () => void;
};
// One opaque telemetry identifier per process, independent of the credential.
// Run ID and epoch remain the sole proof of the current lease.
const instanceId = crypto.randomUUID();
export class AgentWorker {
  private client: WorkerTransport;
  constructor(
    endpoint: string | WorkerTransport,
    token: Token,
    readonly harness: string,
    readonly stateVersion: string,
    private handle: Handler,
    readonly definitionVersion?: string,
  ) {
    const key = handle.binding;
    if (
      key &&
      (key.harness !== harness ||
        key.stateVersion !== stateVersion ||
        (definitionVersion !== undefined &&
          key.definitionVersion !== definitionVersion))
    )
      throw Error("Worker binding does not match the agent definition");
    this.client =
      typeof endpoint === "string" ? new Transport(endpoint, token) : endpoint;
  }
  async run(signal: AbortSignal) {
    let leaseMs = 0;
    while (!signal.aborted) {
      try {
        if (!leaseMs)
          leaseMs = (
            await this.client.rpc("worker", "capabilities", {}, signal)
          ).leaseMs;
        const { work } = await this.client.rpc(
          "worker",
          "claim",
          {
            instanceId,
            harness: this.harness,
            stateVersion: this.stateVersion,
            definitionVersion:
              this.handle.binding?.definitionVersion ?? this.definitionVersion,
            agentId: this.handle.binding?.agentId,
            waitMs: 10000,
          },
          signal,
        );
        if (work) await this.process(work, signal, leaseMs);
      } catch (err) {
        if (signal.aborted) return;
        if (err instanceof Fault && [401, 403].includes(err.status)) throw err;
        if (!(err instanceof Fault && err.code === "FENCED"))
          console.error(
            "worker error",
            err instanceof Error ? err.message : "unknown",
          );
        await delay(500, signal).catch(() => {});
      }
    }
  }
  private async process(initial: Claim, signal: AbortSignal, leaseMs: number) {
    const lost = new AbortController();
    const stop = AbortSignal.any([lost.signal, signal]);
    const renew = () =>
      this.client
        .rpc("worker", "renew", identity(initial), stop)
        .then((reply) => {
          if (reply.stop) lost.abort();
        })
        .catch(() => lost.abort());
    const beat = setInterval(renew, leaseMs / 3);
    const unsubscribe = this.client.onSignal?.(initial, renew);
    try {
      let work: Claim | null = initial;
      while (work && !stop.aborted) {
        const lease = identity(work);
        let change: Data;
        try {
          if (work.phase === "ready" && work.definition.metadata?.knowledge)
            work.documents = (
              await this.client.rpc(
                "worker",
                "context",
                { ...lease, kind: "knowledge" },
                stop,
              )
            ).documents;
          change =
            work.phase === "decide"
              ? { kind: "decision" }
              : await this.handle(work, stop, async (text) => {
                  await this.client.rpc(
                    "worker",
                    "preview",
                    { ...lease, text },
                    stop,
                  );
                });
        } catch {
          change =
            work.phase === "ready" &&
            work.definition.metadata?.knowledge &&
            !work.documents
              ? { kind: "suspend" }
              : { kind: "fail", reason: "Harness step failed", retry: true };
        }
        if (stop.aborted) return;
        if (work.phase === "model" && change.kind === "decision")
          change = { ...change, kind: "response" };
        if (change.kind === "prepare" && work.documents)
          change.materials = work.documents;
        const cmd = {
          ...change,
          ...lease,
          operation: work.operation,
          commitId: crypto.randomUUID(),
        };
        const res: Data = await this.client
          .rpc("worker", "commit", cmd, stop)
          .catch((err) => {
            if (err instanceof Fault && err.status < 500) throw err;
            return this.client.rpc<Data>("worker", "commit", cmd, stop);
          });
        work = res.work;
      }
    } finally {
      unsubscribe?.();
      clearInterval(beat);
      lost.abort();
    }
  }
}
