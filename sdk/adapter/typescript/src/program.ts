import {
  canonical,
  id,
  integer,
  type Data,
  type PatchOp,
  type Definition,
  type Json,
  type Outcome,
  type ProgramCommand,
  type ProgramHistory,
  type ToolRequest,
} from "@agentrt/runtime-sdk";
import {
  defineAgent,
  type DurableContext,
  type StepHandler,
} from "./context.js";
import type { Claim, Handler } from "./index.js";

type Step = { label: string; command: ProgramCommand };
type Yield<T> = Generator<Step, T, Data>;
type Invocation = Pick<ToolRequest, "name" | "args">;
export type ProgramSignal = {
  key: string;
  timeout?: boolean;
  value?: Json;
  subject?: string;
  requestId?: string;
};
export type Inference = {
  decision: { text: string; calls: ToolRequest[] };
  outcomes: Outcome[];
};

export class ProgramContext<S extends Data> {
  readonly input: string;
  readonly business: Data;
  readonly subject: string;
  readonly handler?: string;
  readonly state: S;
  private position = 0;
  private changes: PatchOp[] = [];
  publish(...patch: PatchOp[]) {
    this.changes.push(...structuredClone(patch));
  }
  /** @internal Compare the pending public changes at each replay boundary. */
  get pendingPatch(): readonly PatchOp[] {
    return this.changes;
  }
  constructor(
    private work: Claim,
    private history: ProgramHistory,
    decode: (state: Data) => S,
  ) {
    this.input = work.input;
    this.subject = work.subject;
    this.handler = work.handler;
    this.business = structuredClone(work.business);
    this.state = decode(structuredClone(history.initialState));
  }
  // Replay the controls that were visible at this boundary, never later inputs.
  get controls(): readonly Data[] {
    return structuredClone(
      this.history.frames[this.position]?.controls ?? this.work.controls,
    );
  }
  private *step(label: string, command: ProgramCommand): Yield<Data> {
    const result = yield { label: id(label), command };
    this.changes = [];
    this.position++;
    return result;
  }
  *parallel(label: string, calls: Invocation[]): Yield<Outcome[]> {
    if (!calls.length || calls.length > 64) throw Error("Invalid tool batch");
    const ordered = calls.map(({ name, args }, i) => {
      if (!this.work.definition.tools.some((t) => t.name === name))
        throw Error("Unregistered tool");
      return { callId: "program." + this.position + "." + i, name, args };
    });
    const result = yield* this.step(label, {
      kind: "dispatch",
      calls: ordered,
    });
    return result.outcomes;
  }
  *tool(label: string, name: string, args: Data): Yield<Outcome> {
    return (yield* this.parallel(label, [{ name, args }]))[0];
  }
  activity(label: string, name: string, args: Data) {
    if (!this.work.definition.tools.some((t) => t.name === name && t.activity))
      throw Error("Unregistered activity");
    return this.tool(label, name, args);
  }
  delegate(
    label: string,
    name: string,
    task: string,
    options: {
      agentKey?: string;
      background?: boolean;
      detached?: boolean;
    } = {},
  ) {
    if (
      !this.work.definition.tools.some(
        (t) => t.name === name && t.route === "delegate",
      )
    )
      throw Error("Unregistered delegate");
    return this.tool(label, name, { ...options, task });
  }
  generate(label: string, prompt: string) {
    if (!prompt.trim()) throw Error("Missing prompt");
    return this.infer(label, { programPrompt: prompt });
  }
  *infer(label: string, modelInput: Data): Yield<Inference> {
    const { decision, outcomes } = yield* this.step(label, {
      kind: "prepare",
      modelInput,
    });
    return { decision, outcomes };
  }
  *wait(label: string, key: string, delayMs?: number): Yield<ProgramSignal> {
    const result = yield* this.step(label, {
      kind: "wait",
      key: id(key),
      ...(delayMs !== undefined && { delayMs: delay(delayMs) }),
    });
    return result as ProgramSignal;
  }
  *sleep(label: string, delayMs: number): Yield<void> {
    yield* this.step(label, {
      kind: "wait",
      key: label,
      delayMs: delay(delayMs),
      timerOnly: true,
    });
  }
}
function delay(ms: number) {
  return integer(ms, 0, Number.MAX_SAFE_INTEGER);
}

export interface ProgramSpec<S extends Data> {
  definition: Definition;
  decode: (appState: Data) => S;
  run: (ctx: ProgramContext<S>) => Yield<string>;
  adapter?: Handler;
  model?: StepHandler<Data>;
  tools?: StepHandler<Data>;
}

function advance<S extends Data>(
  spec: ProgramSpec<S>,
  ctx: DurableContext<Data>,
) {
  const w = ctx.work;
  const history = w.program ?? { initialState: w.appState, frames: [] };
  const p = new ProgramContext(w, history, spec.decode);
  const program = spec.run(p);
  let current = program.next();
  const mismatch = () => ({
    kind: "suspend" as const,
    reason: "program_changed" as const,
  });
  for (const entry of history.frames) {
    if (
      current.done ||
      current.value.label !== entry.label ||
      canonical(p.pendingPatch) !== canonical(entry.patch ?? []) ||
      canonical(current.value.command) !== canonical(entry.command)
    )
      return mismatch();
    current = program.next(structuredClone(entry.result));
  }
  const index = history.frames.length;
  const saved = {
    checkpoint: {},
    appState: p.state,
    ...(p.pendingPatch.length && {
      stateChange: {
        baseVersion: w.observable!.version,
        patch: [...p.pendingPatch],
      },
    }),
    consumed: w.controls.map((c) => c.requestId),
  };
  if (current.done)
    return {
      ...saved,
      kind: "complete" as const,
      text: current.value,
      programStep: { index },
    };
  const { label, command } = current.value;
  if (history.frames.some((frame) => frame.label === label)) return mismatch();
  const step = { ...saved, programStep: { index, label } };
  return command.kind === "prepare"
    ? { ...step, ...command, continueAfterModel: true as const }
    : { ...step, ...command };
}

// Only the deterministic generator is re-entered. Model and local tool
// handlers are invoked exclusively for new attempts issued by the runtime.
export function defineProgram<S extends Data>(spec: ProgramSpec<S>) {
  if (spec.definition.tools.some((t) => t.returnDirect))
    throw Error("Program must handle all tool results");
  return defineAgent<Data>({
    adapter: spec.adapter,
    definition: spec.definition,
    decode: (s) => s,
    ready: (ctx) => advance(spec, ctx),
    model: spec.model,
    tools: spec.tools,
    apply: (ctx) => ctx.apply(),
  });
}
