import type {
  Data,
  Binding,
  TurnView,
  RecoveryView,
  ToolRecovery,
  PatchOp,
  OperationRef,
  Meter,
  ToolRequest,
  Outcome,
} from "@agentrt/protocol";

export interface Turn extends TurnView {
  traceparent?: string;
  expiresAt?: number;
  recovery: RecoveryView;
  inputRevision: number;
  messageId: string;
  deferred?: { status: "succeeded" | "failed" | "canceled"; output?: string };
  participantFailure?: boolean;
  ordinal: number;
  business: Data;
  modelWorker?: boolean;
  continueAfterModel?: boolean;
  phase: "ready" | "model" | "tools" | "apply" | "final" | "signal" | "decide";
  revision: number;
  due: number;
  runId?: string;
  epoch: number;
  worker?: string;
  instanceId?: string;
  deadline: number;
  step: number;
  attempt: number;
  modelCalls: number;
  taskBudget?: {
    rootSessionId: string;
    rootTurnId: string;
    maxParallel: number;
  };
  tokens?: { input: number; output: number };
  operation?: OperationRef;
  waitOperation?: OperationRef;
  stepId?: string;
  journal?: {
    base: number;
    head: number;
    digest: string;
    depth: number;
    fields: Record<string, string>;
  };
  modelCostMicros?: number;
  meteredAttempts?: number;
  checkpoint: Data;
  pending: string[];
  controls: Data[];
  signals: Data[];
  applied: string[];
  waitKey?: string;
  program?: {
    initialState: Data;
    steps: {
      label: string;
      controls: Data[];
      patch?: PatchOp[];
      operations: string[];
      delayMs?: number;
      timerOnly?: boolean;
    }[];
  };
  wakeAt?: number;
  parent?: { turnId: string; executionId: string; mode: string };
}
export interface Call extends ToolRequest {
  traceparent?: string;
  executionId: string;
  turnId: string;
  threadId: string;
  stepId: string;
  parentOperationId?: string;
  attemptId?: string;
  runId: string;
  usage?: Meter;
  binding: Binding;
  subject: string;
  status:
    | "approval"
    | "pending"
    | "running"
    | "unknown"
    | "succeeded"
    | "failed"
    | "canceled";
  due: number;
  iteration: number;
  instanceId?: string;
  completionWorker?: string;
  leaseAction?: "start" | "recover" | "cancel";
  observationFailures?: number;
  retryAt?: number;
  stages?: { id: string; name: string; iteration: number; done: boolean }[];
  ordinal: number;
  owner?: string;
  deadline: number;
  handle?: string;
  delegateMode?: string;
  cancel?: boolean;
  outcome?: Outcome;
  interactionId?: string;
  denied?: boolean;
  deviceAdmitted?: boolean;
  reason?: string;
  output?: string;
  offset?: number;
}
export const terminal = (turn: Turn) =>
  ["failed", "succeeded", "canceled"].includes(turn.status);
export function visible(t: Turn): TurnView {
  const {
    turnId,
    threadId,
    status,
    subject,
    input,
    output,
    reason,
    createdAt,
    updatedAt,
    expiresAt,
  } = t;
  return {
    turnId,
    threadId,
    status,
    subject,
    input,
    output,
    reason,
    createdAt,
    updatedAt,
    expiresAt,
    ...(t.placement && { placement: t.placement }),
    revision: t.revision,
    messageId: t.messageId,
    inputRevision: t.inputRevision,
    handler: t.handler,
    participantOf: t.participantOf,
    participants: t.participants,
    recovery: t.recovery,
    maxModelCalls: t.maxModelCalls,
    maxTokensPerTurn: t.maxTokensPerTurn,
  };
}
export function toolRecovery(c: Call): ToolRecovery | undefined {
  if (c.outcome) return;
  if (c.status === "unknown") return { state: "verification_required" };
  if (c.reason === "workspace_unavailable")
    return { state: "workspace_unavailable" };
  if (c.retryAt !== undefined) return { state: "retrying", retryAt: c.retryAt };
  if (c.observationFailures)
    return {
      state: "checking",
      failures: c.observationFailures,
      retryAt: c.owner ? undefined : c.due,
    };
}
export function publicCall(c: Call) {
  const {
    executionId,
    callId,
    turnId,
    threadId,
    status,
    name,
    interactionId,
    reason,
    offset,
    cancel,
  } = c;
  return {
    executionId,
    callId,
    turnId,
    threadId,
    status,
    name,
    interactionId,
    reason,
    offset,
    cancel,
    ...(c.denied && { denied: true }),
    operationId: c.executionId,
    ...(c.binding.metadata?.deviceId && {
      deviceId: c.binding.metadata.deviceId,
    }),
    toolRecovery: toolRecovery(c),
    stepId: c.stepId,
    attemptId: c.attemptId,
    resultId: c.outcome?.resultId,
  };
}
