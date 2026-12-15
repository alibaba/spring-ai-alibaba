export type OperationKind =
  | "model"
  | "tool"
  | "delegate"
  | "retrieval"
  | "compaction"
  | "interaction"
  | "timer"
  | "activity";
export type OperationStatus =
  | "scheduled"
  | "waiting"
  | "running"
  | "unknown"
  | "succeeded"
  | "failed"
  | "canceled";
export interface OperationRef {
  operationId: string;
  stepId: string;
  attemptId?: string;
}
export type Meter = { input: number; output: number; costMicros?: number };
export interface AttemptView {
  attemptId: string;
  runId: string;
  number: number;
  action: string;
  startedAt: number;
  endedAt?: number;
  status: OperationStatus | "lost";
  usage?: Meter;
}
/** Public recovery state. Provider handles and response bodies stay private. */
export type ToolRecovery =
  | { state: "checking"; failures: number; retryAt?: number }
  | { state: "retrying"; retryAt: number }
  | { state: "workspace_unavailable" | "verification_required" };
export interface OperationView extends OperationRef {
  toolRecovery?: ToolRecovery;
  turnId: string;
  kind: OperationKind;
  name: string;
  parentOperationId?: string;
  callId?: string;
  status: OperationStatus;
  createdAt: number;
  updatedAt: number;
  resultId?: string;
  appliedAt?: number;
  attempts: AttemptView[];
}
export type RecoveryView = {
  consecutiveLostRuns: number;
  maxLostRuns: number;
  lastProgressRevision: number;
};
