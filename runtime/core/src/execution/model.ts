import { deviceTarget } from "../shared/records.js";
import { recordModel, applyOperation } from "./operations.js";
import { check, id, obj, type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { NEVER, uuid, conflict, type Thread } from "../shared/records.js";
import { publicCall, type Turn, type Call } from "./records.js";
import { argumentsFor } from "../shared/arguments.js";
import { saveCall } from "./store.js";
import { finish, launch, resolveCall, advance, release } from "./turn.js";

export async function response(c: Context, th: Thread, t: Turn, d: Data) {
  conflict(t.phase === "model", "no model step pending");
  const decision = obj(d.decision);
  check(
    typeof decision.text === "string" &&
      Array.isArray(decision.calls) &&
      decision.calls.length <= 64,
    "invalid decision",
  );
  check(decision.text || decision.calls.length, "empty model decision");
  const ids = new Set<string>();
  for (const raw of decision.calls) {
    const call = obj(raw);
    check(
      th.definition.tools.some((x) => x.name === id(call.name)),
      "unregistered tool",
    );
    obj(call.args);
    const key = id(call.callId, "callId");
    conflict(!ids.has(key), "duplicate tool identity");
    ids.add(key);
  }
  const result = {
    decision,
    checkpoint: obj(d.checkpoint),
    usage: d.usage,
    rawResponse: d.rawResponse,
  };
  await recordModel(c, t, result, d.usage);
  t.phase = "decide";
}
export async function decision(c: Context, th: Thread, t: Turn) {
  conflict(
    t.phase === "decide" && t.operation,
    "missing durable model response",
  );
  const ref = t.operation;
  const d = await applyOperation(c, t.turnId, ref.operationId);
  const decision = d.decision;
  t.checkpoint = d.checkpoint;
  t.attempt = 0;
  t.step++;
  delete t.operation;
  await c.event(
    "model.committed",
    {
      ...ref,
      step: t.step,
      calls: decision.calls.length,
      usage: d.usage ?? {},
    },
    t,
  );
  const more = t.continueAfterModel;
  delete t.continueAfterModel;
  if (more) t.checkpoint = { ...t.checkpoint, modelResult: decision };
  if (!decision.calls.length && (more || t.controls.length)) {
    t.phase = "ready";
    return;
  }
  if (decision.calls.length === 0) {
    th.checkpoint = t.checkpoint;
    await c.saveThread(th);
    await finish(c, t, "succeeded", decision.text);
    return;
  }
  await dispatch(c, th, t, decision.calls, ref);
  t.program?.steps.at(-1)?.operations.push(...t.pending);
}
export async function dispatch(
  c: Context,
  th: Thread,
  t: Turn,
  calls: Data[],
  ref: { stepId: string; operationId?: string },
) {
  check(
    Array.isArray(calls) && calls.length > 0 && calls.length <= 64,
    "invalid tool batch",
  );
  // Reject the batch before publishing any branch. A partial launch can
  // otherwise strand a sibling waiting for a human approval.
  if (
    t.taskBudget &&
    calls.filter((call) =>
      th.definition.tools.some(
        (tool) => tool.name === call.name && tool.metadata?.childTask === true,
      ),
    ).length > t.taskBudget.maxParallel
  ) {
    await finish(c, t, "failed", "Task parallelism reached");
    return;
  }
  t.pending = [];
  t.phase = "tools";
  release(t);
  for (const [index, raw] of calls.entries()) {
    const name = id(raw.name),
      args = obj(raw.args);
    const registered = th.definition.tools.find((tool) => tool.name === name);
    check(registered, "unregistered tool");
    const deviceId = t.placement?.tools[name];
    const binding =
      deviceId && Object.hasOwn(t.placement!.tools, name)
        ? {
            ...registered,
            route: "hands" as const,
            target: deviceTarget(c.sk, c.session.owner, deviceId),
            approval: true,
            metadata: { deviceId },
            credentialRef: undefined,
            completionSubject: undefined,
          }
        : registered.route === "hands" && c.session.devices?.[name]
          ? {
              ...registered,
              target: c.session.devices[name],
              manifest: c.session.manifests?.[name] ?? registered.manifest,
            }
          : registered;
    const call: Call = {
      traceparent: t.traceparent,
      executionId: uuid(),
      runId: t.runId!,
      stepId: ref.stepId,
      parentOperationId: ref.operationId,
      turnId: t.turnId,
      threadId: t.threadId,
      callId: id(raw.callId, "callId"),
      subject: t.subject,
      ordinal: t.step * 100 + index,
      name,
      args,
      binding,
      ...(binding.target?.startsWith("personal:") && { deviceAdmitted: false }),
      iteration: 0,
      status: binding.approval ? "approval" : "pending",
      deadline: 0,
      due: NEVER,
      interactionId: binding.approval ? uuid() : undefined,
    };
    t.pending.push(call.executionId);
    await saveCall(c, call, true);
    const valid = argumentsFor(binding.schema)(args);
    await c.event(
      valid && binding.approval ? "approval.requested" : "tool.registered",
      publicCall(call),
      t,
    );
    if (!valid) {
      await resolveCall(
        c,
        t,
        call,
        "failed",
        { error: "Tool arguments do not match the published input schema" },
        false,
      );
    } else if (!binding.approval) await launch(c, t, call);
  }
  await advance(c, t);
}
