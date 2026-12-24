import type {
  Data,
  Definition,
  ToolRequest,
  Outcome,
  Meter,
  PatchOp,
  StateChange,
} from "@agentrt/runtime-sdk";
import type { Claim, Handler } from "./index.js";

type Saved<S> = { checkpoint: S; appState: Data; stateChange?: StateChange };
export type Transition<S extends Data> =
  | { kind: "suspend"; reason: "program_changed" }
  | (Saved<S> &
      (
        | { kind: "dispatch"; calls: ToolRequest[] }
        | { kind: "apply"; resultIds: string[] }
        | {
            kind: "prepare";
            modelInput: Data;
            continueAfterModel: true;
            purpose?: "compaction";
          }
        | {
            kind: "decision";
            decision: { text: string; calls: ToolRequest[] };
            usage?: Meter;
            rawResponse?: Data;
          }
        | { kind: "complete"; text: string }
        | { kind: "wait"; key: string; wakeAt?: number }
        | {
            kind: "local";
            results: {
              executionId: string;
              result: unknown;
              failed?: boolean;
            }[];
          }
      ));

export class DurableContext<S extends Data> {
  readonly state: S;
  readonly businessState: Data;
  get outcomes(): Outcome[] {
    return this.work.outcomes;
  }
  constructor(
    readonly work: Claim,
    readonly signal: AbortSignal,
    readonly preview: (s: string) => Promise<void>,
    decode: (checkpoint: Data) => S,
  ) {
    this.state = decode(structuredClone(work.checkpoint));
    this.businessState = structuredClone(work.appState);
  }
  private change?: StateChange;
  publish(...patch: PatchOp[]) {
    if (!this.work.observable) throw Error("No public state in this step");
    this.change ??= { baseVersion: this.work.observable.version, patch: [] };
    this.change.patch.push(...patch);
  }
  private save() {
    return {
      checkpoint: this.state,
      appState: this.businessState,
      stateChange: this.change,
      consumed: this.work.controls.map((c) => c.requestId),
    };
  }
  tools(...calls: ToolRequest[]): Transition<S> {
    return { ...this.save(), kind: "dispatch", calls };
  }
  wait(key: string, wakeAt?: number): Transition<S> {
    return { ...this.save(), kind: "wait", key, wakeAt };
  }
  infer(modelInput: Data, purpose?: "compaction"): Transition<S> {
    return {
      ...this.save(),
      kind: "prepare",
      modelInput,
      purpose,
      continueAfterModel: true,
    };
  }
  respond(
    text: string,
    calls: ToolRequest[] = [],
    usage?: Meter,
    rawResponse?: Data,
  ): Transition<S> {
    return {
      ...this.save(),
      kind: "decision",
      decision: { text, calls },
      usage,
      rawResponse,
    };
  }
  apply(): Transition<S> {
    return {
      ...this.save(),
      kind: "apply",
      resultIds: this.outcomes.map((x) => x.resultId),
    };
  }
  complete(text: string): Transition<S> {
    return { ...this.save(), kind: "complete", text };
  }
}
export type StepHandler<S extends Data> = (
  context: DurableContext<S>,
) => Transition<S> | Promise<Transition<S>>;
export type AgentSpec<S extends Data> = {
  definition: Definition;
  adapter?: Handler;
  decode: (saved: Data) => S;
  ready: StepHandler<S>;
  model?: StepHandler<S>;
  apply?: StepHandler<S>;
  tools?: StepHandler<S>;
};
// Each handler produces a single durable transition. Arbitrary closures are never replayed.
export function defineAgent<S extends Data>(spec: AgentSpec<S>) {
  const d = structuredClone(spec.definition);
  const handle: Handler = async (work, signal, preview) => {
    const def = work.definition;
    if (
      def.id !== d.id ||
      def.harness !== d.harness ||
      def.version !== d.version ||
      def.stateVersion !== d.stateVersion
    )
      throw Error("Agent definition mismatch");
    const phase = work.phase;
    if (
      phase !== "ready" &&
      phase !== "model" &&
      phase !== "apply" &&
      phase !== "tools"
    )
      throw Error("Invalid phase");
    const step = spec[phase];
    if (!step && spec.adapter && (phase === "model" || phase === "tools"))
      return spec.adapter(work, signal, preview);
    if (!step) throw Error("Missing handler for " + phase);
    return step(new DurableContext(work, signal, preview, spec.decode));
  };
  const binding = Object.freeze({
    agentId: d.id,
    definitionVersion: d.version,
    harness: d.harness,
    stateVersion: d.stateVersion,
  });
  return {
    definition: structuredClone(d),
    handle: Object.assign(handle, { binding }),
  };
}
