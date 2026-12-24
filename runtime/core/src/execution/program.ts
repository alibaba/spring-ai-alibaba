import {
  check,
  id,
  integer,
  obj,
  type Data,
  type ProgramFrame,
  type ProgramHistory,
} from "@agentrt/protocol";
import type { Context } from "../shared/context.js";
import { conflict, NEVER, type Thread } from "../shared/records.js";
import type { Turn } from "./records.js";
import { programOperations } from "./operations.js";

// The per-Turn journal contains references. Payloads come from the same
// applied operations used by ordinary Harness workers and are never re-issued.
export function beginProgramStep(c: Context, th: Thread, t: Turn, d: Data) {
  const advancing =
    t.phase === "ready" &&
    ["prepare", "dispatch", "wait", "complete"].includes(d.kind);
  if (d.programStep === undefined) {
    conflict(!advancing || !t.program, "missing program position");
    check(
      d.delayMs === undefined && d.timerOnly === undefined,
      "program wait required",
    );
    return;
  }
  conflict(advancing, "program not ready");
  const position = obj(d.programStep);
  const prior = t.program?.steps ?? [];
  conflict(
    position.index === prior.length && (t.program || !t.step),
    "program position changed",
  );
  if (d.kind === "complete") return;
  const label = id(position.label, "program step");
  conflict(!prior.some((x) => x.label === label), "program label reused");
  check(
    !th.definition.tools.some((x) => x.returnDirect),
    "program must handle all tool results",
  );
  const step: NonNullable<Turn["program"]>["steps"][number] = {
    label,
    controls: t.controls.slice(0, d.consumed?.length ?? 0),
    operations: [],
    ...(d.stateChange && { patch: d.stateChange.patch }),
  };
  if (d.kind === "wait") {
    check(d.wakeAt === undefined, "program waits use a relative delay");
    if (d.delayMs !== undefined)
      step.delayMs = integer(d.delayMs, 0, NEVER - c.now);
    if (d.timerOnly !== undefined) {
      check(
        d.timerOnly === true && step.delayMs !== undefined,
        "missing timer delay",
      );
      step.timerOnly = true;
    }
  } else if (d.kind === "prepare") {
    check(
      d.continueAfterModel === true && d.purpose === undefined,
      "program inference must resume",
    );
    obj(d.modelInput);
  }
  if (prior.length >= (th.definition.maxSteps ?? 32)) return "limit" as const;
  t.program ??= { initialState: th.appState, steps: [] };
  t.program.steps.push(step);
  return step;
}

export function timerOnly(t: Turn) {
  return t.program?.steps.at(-1)?.timerOnly === true;
}

export async function programHistory(
  c: Context,
  t: Turn,
): Promise<ProgramHistory | undefined> {
  if (!t.program || t.phase !== "ready") return;
  const get = await programOperations(c, t);
  const frames = t.program.steps.map(
    ({
      label,
      controls,
      patch,
      operations,
      delayMs,
      timerOnly,
    }): ProgramFrame => {
      const frame = { label, controls, ...(patch && { patch }) };
      const entries = operations.map(get);
      const first = entries[0];
      conflict(first, "missing program step");
      if (first.view.kind === "timer" || first.view.kind === "interaction") {
        return {
          ...frame,
          command: {
            kind: "wait",
            key: first.view.name,
            ...(delayMs !== undefined && { delayMs }),
            ...(timerOnly && { timerOnly }),
          },
          result: first.result,
        };
      }
      if (first.view.kind === "model") {
        return {
          ...frame,
          command: { kind: "prepare", modelInput: first.input.modelInput },
          result: {
            decision: first.result.decision,
            outcomes: entries.slice(1).map((e) => e.result),
          },
        };
      }
      return {
        ...frame,
        command: {
          kind: "dispatch",
          calls: entries.map(({ view, input }) => ({
            callId: view.callId!,
            name: view.name,
            args: input.args,
          })),
        },
        result: { outcomes: entries.map((e) => e.result) },
      };
    },
  );
  return { initialState: t.program.initialState, frames };
}
