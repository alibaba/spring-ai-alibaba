import {
  check,
  obj,
  type Json,
  type Data,
  type ObservableState,
  type PatchOp,
} from "./state.js";
export * from "./state.js";
import type { OperationRef, RecoveryView } from "./operations.js";
export * from "./operations.js";
export const VERSION = "agentrt.v1" as const;
export type Role = "owner" | "editor" | "viewer" | "approver";
export type Principal = {
  tenant: string;
  subject: string;
  kind:
    | "user"
    | "worker"
    | "hands"
    | "admin"
    | "connector"
    | "relay"
    | "completion";
  target?: string;
  owner?: string;
  harnesses?: string[];
  /** Authorized model routes for a Worker. Missing means unbound definitions only. */
  modelRoutes?: string[];
  workerRole?: "agent" | "model";
  queues?: string[];
  dispatch?: "rocketmq";
  agentIds?: string[];
  definitionVersions?: string[];
  capabilities?: string[];
  /** Set by a trusted request authenticator, never by the JSON payload. */
  platform?: { sessionId: string; operation: string; digest: string };
};
export type SessionKey = { sessionId: string; threadId?: string };
export type ToolRoute =
  "local" | "connector" | "hands" | "callback" | "delegate";
export interface Binding {
  name: string;
  description: string;
  schema: Data;
  route: ToolRoute;
  target?: string;
  credentialRef?: string;
  /** Subject permitted to push completion of an accepted external job. */
  completionSubject?: string;
  metadata?: Data;
  approval?: boolean;
  idempotent?: boolean;
  /** Maximum starts for an idempotent in-process tool. */
  maxAttempts?: number;
  returnDirect?: boolean;
  activity?: boolean;
  allowDetached?: boolean;
  persistentDelegate?: boolean;
  manifest?: string;
  workspace?: string;
}
export type Definition = {
  id: string;
  version: string;
  harness: string;
  stateVersion: string;
  instructions: string;
  tools: Binding[];
  model?: string;
  modelRoute?: string;
  modelExecution?: "inline" | "worker";
  queue?: string;
  requiredCapabilities?: string[];
  handlers?: Record<string, { concurrency: "queue" | "join" | "reject" }>;
  modelOptions?: {
    temperature?: number;
    topP?: number;
    maxTokens?: number;
    parallelToolCalls?: boolean;
    toolChoice?: "none" | "auto" | "required";
    reasoning?: "minimal" | "low" | "medium" | "high" | "xhigh";
  };
  skills?: Record<string, string>;
  maxSteps?: number;
  maxAttempts?: number;
  maxLostRuns?: number;
  maxTokensPerTurn?: number;
  /** Price for one million tokens, expressed in millionths of the billing unit. */
  prices?: { inputMicrosPerMillion: number; outputMicrosPerMillion: number };
  historyTurns?: number;
  maxDelegates?: number;
  maxConcurrentDelegates?: number;
  metadata?: Data;
};
export type TurnStatus =
  | "queued"
  | "running"
  | "waiting"
  | "paused"
  | "canceling"
  | "succeeded"
  | "failed"
  | "canceled"
  | "interrupted";
/** Reviewed, user-visible data only. Native checkpoints stay with their session. */
export type SessionTransfer = {
  format: "agentrt.context.v1";
  source: {
    service: "cloud" | "local";
    sessionId: string;
    sequence: string;
    agentId: string;
    version: string;
    harness: string;
  };
  history: { turnId: string; input: string; output: string }[];
  summary?: string;
  resources?: { name: string; text: string }[];
};
export type TransferPreview = { context: SessionTransfer; digest: string };

/** Missing device bindings run on the session host. Each Turn pins its own revision. */
export type ExecutionPlacement = {
  revision: number;
  harnessDevice?: string;
  tools: Record<string, string>;
};
export type PlacementView = ExecutionPlacement & {
  capabilities?: {
    protocol: "agentrt.v1";
    contextFormat: "agentrt.context.v1";
    service: "local" | "cloud";
    deviceExecution: boolean;
    harnessVersion?: string;
  };
  deviceStatus?: Record<string, "online" | "offline" | "changed">;
  inferenceBlocked?: "incompatible_checkpoint" | "private_context";
  harness: string;
  stateVersion: string;
  definitionVersion: string;
  model?: string;
  portable: boolean;
  availableTools: string[];
  blockers: string[];
  devices: {
    deviceId: string;
    confirmation: string;
    tools: string[];
    inference: boolean;
    workspace: string;
    manifest: string;
    modelEndpoint?: string;
    expires: number;
  }[];
};
export type TurnView = {
  placement?: ExecutionPlacement;
  messageId?: string;
  inputRevision?: number;
  handler?: string;
  participantOf?: { turnId: string; threadId: string };
  participants?: string[];
  recovery?: RecoveryView;
  revision?: number;
  maxModelCalls?: number;
  maxTokensPerTurn?: number;
  turnId: string;
  threadId: string;
  subject: string;
  input: string;
  expiresAt?: number;
  status: TurnStatus;
  createdAt: number;
  updatedAt: number;
  output?: string;
  reason?: string;
};
export type ToolRequest = { callId: string; name: string; args: Data };
export type Outcome = {
  callId: string;
  executionId: string;
  name: string;
  result: Json;
  failed: boolean;
  resultId: string;
};
export type ToolCompletion = {
  sessionId: string;
  executionId: string;
  handle: string;
  receiptId: string;
  status: "succeeded" | "failed" | "canceled";
  result?: Json;
};
export type ToolCompletionReceipt = Pick<
  ToolCompletion,
  "executionId" | "status"
> & { resultId: string };
export type SessionMessage = {
  inputKind?: "steer" | "inject";
  requestId?: string;
  inputRevision?: number;
  messageId: string;
  turnId: string;
  threadId: string;
  sequence: string;
  createdAt: number;
} & (
  | { role: "user" | "assistant"; text: string; subject?: string }
  | {
      role: "tool";
      name: string;
      executionId: string;
      status: string;
      resultId?: string;
    }
);
export type CheckpointPage = {
  headPosition: number;
  items: {
    position: number;
    turnId?: string;
    createdAt: number;
    canRestore?: boolean;
    reason?: string;
  }[];
};
export type HistoryPage = {
  items: SessionMessage[];
  cursor: string | null;
  hasMore: boolean;
};
export type EventRecord = {
  sessionId: string;
  threadId?: string;
  turnId?: string;
  seq: string;
  cursor: string;
  type: string;
  at: number;
  data: Data;
};
export type Artifact = {
  artifactId: string;
  sessionId: string;
  turnId?: string;
  name: string;
  bytes: number;
  sha256: string;
  createdAt: number;
  subject: string;
};
export type Snapshot = {
  windowSize?: number;
  historyCursor?: string | null;
  origin?: SessionTransfer["source"];
  placement?: ExecutionPlacement;
  messages?: SessionMessage[];
  pendingInputs?: {
    turnId: string;
    action?: "steer" | "inject";
    sourceTurnId?: string;
    subject: string;
    input: string;
    requestId: string;
  }[];
  sequence: string;
  artifacts: Artifact[];
  sessionId: string;
  title: string;
  cursor: string;
  threads: Data[];
  turns: TurnView[];
  interactions: Data[];
  tools: Data[];
  closed: boolean;
  role: Role;
};
export type Receipt = {
  requestId: string;
  turnId: string;
  status: string;
  messageId: string;
  cursor: string;
  disposition: "started" | "queued" | "joined" | "rejected";
  participantId?: string;
};
export type Lease = {
  sessionId: string;
  threadId: string;
  turnId: string;
  epoch: number;
  runId: string;
  revision: number;
};
/** An explicit program can only resume through committed operation boundaries. */
export type ProgramCommand =
  | { kind: "dispatch"; calls: ToolRequest[] }
  | { kind: "prepare"; modelInput: Data }
  | { kind: "wait"; key: string; delayMs?: number; timerOnly?: boolean };
export type ProgramFrame = {
  patch?: PatchOp[];
  label: string;
  command: ProgramCommand;
  controls: Data[];
  result: Data;
};
export type ProgramHistory = { initialState: Data; frames: ProgramFrame[] };
export type Work = Lease & {
  traceparent?: string;
  program?: ProgramHistory;
  messageId?: string;
  handler?: string;
  participantOf?: TurnView["participantOf"];
  observable?: ObservableState;
  operation?: OperationRef;
  modelInput?: Data;
  input: string;
  definition: Definition;
  checkpoint: Data;
  outcomes: Outcome[];
  controls: Data[];
  subject: string;
  business: Data;
  attempt: number;
  phase: string;
  appState: Data;
};
export type ApiGroup = "session" | "worker" | "execution" | "admin";
export const operations = {
  session: [
    "create",
    "list",
    "get",
    "openThread",
    "submit",
    "receipt",
    "pending",
    "authorizeTool",
    "grant",
    "turn",
    "runs",
    "jobs",
    "snapshot",
    "events",
    "consume",
    "ack",
    "history",
    "checkpoints",
    "restore",
    "control",
    "cancelBatch",
    "close",
    "share",
    "fork",
    "usage",
    "graph",
    "artifacts",
    "download",
    "upload",
    "members",
    "handoff",
    "exportContext",
    "importContext",
    "placement",
    "configurePlacement",
    "device",
  ],
  worker: [
    "presence",
    "confirmSignal",
    "claim",
    "renew",
    "commit",
    "preview",
    "capabilities",
    "artifact",
    "context",
  ],
  execution: [
    "presence",
    "complete",
    "stage",
    "claim",
    "renew",
    "observe",
    "output",
    "get",
    "heartbeat",
  ],
  admin: [
    "reconcile",
    "health",
    "inspect",
    "expire",
    "overview",
    "diagnostics",
    "workers",
    "drain",
    "compact",
    "purge",
    "access",
    "poll",
    "ack",
    "wake",
  ],
} as const;
export function id(value: unknown, name = "id"): string {
  check(
    typeof value === "string" &&
      /^[A-Za-z0-9][a-zA-Z0-9_.:-]{0,127}$/.test(value),
    "invalid " + name,
  );
  return value;
}
export function content(v: unknown, k = "text", max = 128 * 1024): string {
  check(typeof v === "string" && v.trim() && v.length <= max, "invalid " + k);
  return v;
}
export function integer(v: unknown, lo: number, hi: number): number {
  check(
    typeof v === "number" && Number.isSafeInteger(v) && v >= lo && v <= hi,
    "integer out of range",
  );
  return v;
}
// Parse from tokens so escaped duplicates cannot silently overwrite a command.
export function parseStrict(raw: string): any {
  let i = 0;
  const token =
    /"(?:[^"\\\x00-\x1f]|\\(?:["\\/bfnrt]|u[0-9a-fA-F]{4}))*"|-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?|null|true|false|[{}\[\],:]/y;
  function space() {
    while (i < raw.length && /[ \r\n\t]/.test(raw[i])) i++;
  }
  function next() {
    space();
    token.lastIndex = i;
    const m = token.exec(raw);
    check(m, "malformed JSON");
    i = token.lastIndex;
    return m[0];
  }
  function read(depth = 0): any {
    check(depth <= 64, "JSON too deep");
    const t = next();
    if (t === "{" || t === "[") {
      const end = t === "{" ? "}" : "]";
      const v: any = t === "{" ? Object.create(null) : [];
      space();
      if (raw[i] === end) {
        i++;
        return v;
      }
      while (true) {
        if (t === "{") {
          const k = next();
          check(k.startsWith('"') && next() === ":", "invalid key");
          const key = JSON.parse(k);
          check(
            !Object.hasOwn(v, key) &&
              !["__proto__", "prototype", "constructor"].includes(key),
            "duplicate or invalid key",
          );
          v[key] = read(depth + 1);
        } else v.push(read(depth + 1));
        const sep = next();
        if (sep === end) return v;
        check(sep === ",", "invalid separator");
      }
    }
    check(!["}", "]", ",", ":"].includes(t), "invalid JSON");
    const val = JSON.parse(t);
    if (typeof val === "number") {
      check(
        Number.isFinite(val) && Math.abs(val) <= Number.MAX_SAFE_INTEGER,
        "unsafe number, encode as string",
      );
      const digits = (s: string) =>
        s
          .toLowerCase()
          .split("e")[0]
          .replace(/[-.]/g, "")
          .replace(/^0+|0+$/g, "");
      check(digits(t) === digits(String(val)), "numeric precision loss");
    }
    return val;
  }
  const result = read();
  space();
  check(i === raw.length, "trailing input");
  return result;
}
export function decode(raw: string): Data {
  const envelope = obj(parseStrict(raw));
  check(
    envelope.version === VERSION,
    "unsupported protocol version",
    "VERSION",
  );
  check(
    Object.keys(envelope).every((k) => ["version", "data"].includes(k)),
    "unknown envelope field",
  );
  return obj(envelope.data);
}
export type { Method } from "./methods.js";
