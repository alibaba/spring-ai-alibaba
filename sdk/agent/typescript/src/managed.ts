import type { ExecutionPlacement, PlacementView } from "@agentrt/runtime-sdk";
import type {
  OperationView,
  RecoveryView,
  ToolRecovery,
} from "./operations.js";
export * from "./operations.js";
import { followState, type ObservableState } from "./state.js";
export {
  applyStateChange,
  type ObservableState,
  type StateChange,
  type PatchOp,
} from "./state.js";
import { Fault, type Data } from "./shared.js";
import { delay, type Token } from "./shared.js";

import {
  ManagedMemoryStore,
  ManagedWorkspace,
  PERSONAL_AGENT,
  type AgentPublication,
  type ManagedDefinition,
  type ManagedWorkspaceInfo,
  type MemoryStoreInfo,
} from "./resources.js";
export * from "./resources.js";
export interface ManagedPage<T> {
  items: T[];
  cursor: string | null;
}
export interface ManagedCapabilities {
  commands: string[];
  checkpoints: boolean;
  restore: boolean;
  fork: boolean;
  files: boolean;
  artifacts: boolean;
  webhooks: boolean;
}
export interface ManagedMessage {
  role: "user" | "assistant" | "tool";
  createdAt: number;
  subject?: string;
  name?: string;
  status?: string;
  executionId?: string;
  resultId?: string;
  turnId: string;
  threadId: string;
  messageId: string;
  sequence: string;
  message?: Data;
  text?: string;
  requestId?: string;
}
export interface ManagedCheckpoint {
  position: string;
  headPosition: string;
  turnId?: string;
  createdAt?: number;
}
export type LifecycleFilter = "active" | "archived" | "all";
export interface Space {
  tenant: string;
  name: string;
  displayName: string;
  kind: "personal" | "shared" | "global";
  roles: string[];
}
export interface ManagedAgent {
  id: string;
  agentKey: string;
  displayName: string;
  status: string;
  version: number;
  namespace: string;
  tenant: string;
}
export interface ManagedJob {
  jobId: string;
  threadId: string;
  parentId: string;
  executionId: string;
  mode: string;
  status: string;
  reason?: string;
  waitingOn?: string[];
  output?: string;
}
export interface EvaluationTrace {
  schemaVersion: "1";
  sessionId: string;
  runId: string;
  input: string;
  expectedOutput: string;
  operations: NonNullable<ManagedRun["operations"]>;
}
export interface ManagedRun {
  placement?: ExecutionPlacement;
  operations?: OperationView[];
  steps?: { run_id: string; seq: number | string; kind: string }[];
  remaining?: { modelCalls?: number; tokens?: number };
  recovery?: RecoveryView;
  tokens?: { input: number; output: number };
  runId: string;
  thread: { threadId: string };
  status: string;
  revision: number;
  inputMessageId: string;
  inputText?: string;
  inputRevision: number;
  waiting?: Data;
  output?: { content?: Data[] };
  error?: unknown;
  cancellationRequested: boolean;
}
export type SharedRole = "viewer" | "contributor" | "approver";
export interface SessionMembers {
  role: SharedRole | "owner";
  members: {
    user: string;
    username: string;
    role: SharedRole;
    expiresAt: number;
  }[];
  channels: {
    id: string;
    user: string;
    source: { channel: string; subject: string };
    expiresAt: number;
  }[];
}
export interface ChannelBinding {
  endpoint: string;
  tenant: string;
  sessionId: string;
  channel: string;
  subject: string;
  id: string;
  token: string;
  expiresAt: number;
}
export interface TeamDecision {
  revision: number;
  expiresAt: number;
  budget?: {
    deadline: number;
    used: number;
    maxParallel: number;
    maxModelCalls: number;
  };
  history?: {
    revision: number;
    approver: string;
    at: number;
    reason: string;
  }[];
  evidence?: { issueId: string; sourceRef: string };
  rootRunId: string;
  sessionId: string;
  runId: string;
  interactionId: string;
  initiator: string;
  approver: string;
  at: number;
  approved: boolean;
  state: string;
  executionId?: string;
  issueId?: string;
  arguments: { title: string; description: string };
}
export interface ManagedView {
  /** Runtime protocol identifier, available on detailed views. */
  executionEngine?: string;
  executionResources?: {
    definitionVersion: string;
    modelRoute: string;
    modelConfigVersion: string;
    agentVersion?: number;
    workspaceVersion?: number;
    skills?: Record<string, string>;
    files?: Record<string, string>;
  };
  /** Last release received via RocketMQ. The existing session keeps its pinned resource version. */
  latestAgentVersion?: number;
  definitionVersion?: string;
  teamwork?: boolean;
  collaborative?: boolean;
  role?: SessionMembers["role"];
  authors?: Record<string, { username: string; channel?: string }>;
  deviceId?: string;
  id: string;
  agentId: string;
  tenant: string;
  namespace: string;
  lifecycle: string;
  createdAt: number;
  resource: { agentVersion: number };
  metadata: { title?: string; metadata?: Record<string, string> };
  snapshot: {
    windowSize?: number;
    historyCursor?: string | null;
    placement?: ExecutionPlacement;
    origin?: import("@agentrt/runtime-sdk").SessionTransfer["source"];
    session: { sessionId: string };
    sequence: string;
    cursor: string;
    runs: ManagedRun[];
    projection: Record<string, Record<string, Data>>;
  };
}
export interface ManagedEvent {
  schemaVersion: string;
  eventId: string;
  session: { sessionId: string };
  sequence: string;
  cursor: string;
  type: string;
  turnId?: string;
  runId?: string;
  threadId?: string;
  data: Data;
}
export interface ManagedFile {
  id: string;
  name: string;
  mediaType: string;
  size: number;
  sha256: string;
}
export interface ManagedArtifact extends ManagedFile {
  fileId: string;
}
export interface ManagedReceipt {
  runId: string;
  requestId: string;
}
export interface ManagedStreamOptions {
  windowSize?: number;
  cursor?: string;
  sequence?: string;
  fromSnapshot?: boolean;
  preview?: boolean;
  reconnect?: boolean;
  signal?: AbortSignal;
  onConnection?: (state: "connected" | "reconnecting") => void;
}
export type ManagedUpdate =
  | { type: "snapshot"; snapshot: ManagedSnapshot }
  | { type: "committed"; event: ManagedEvent }
  | { type: "preview"; preview: Data };
export type ManagedSnapshot = ReturnType<typeof projectSession>;
export type ManagedTurn = ManagedSnapshot["turns"][number];
const segment = (id: string) => {
  if (!id || id === "." || id === ".." || /[\r\n/\\]/.test(id))
    throw new Fault("INVALID_ID", "Invalid resource identifier");
  return encodeURIComponent(id);
};
const messageText = (msg?: Data) =>
  msg?.content
    ?.filter((b: Data) => b.type === "text")
    .map((b: Data) => b.text)
    .join("") as string | undefined;
function projectSession(view: ManagedView) {
  const { cursor, sequence } = view.snapshot;
  const p = view.snapshot.projection ?? {};
  const runs = view.snapshot.runs ?? [];
  const canApprove =
    !view.collaborative || view.role === "approver" || view.role === "owner";
  const interactions = Object.values(p.interactions ?? {})
    .filter(
      (i) =>
        i.kind === "confirmation" && i.status === "pending" && !i.automatic,
    )
    .map((i) => ({
      interactionId: String(i.id),
      turnId: String(i.turnId ?? i.runId),
      executionId: String(i.requestId),
      name: String(i.call?.name ?? "tool"),
      ...(i.deviceId && { deviceId: String(i.deviceId) }),
      args:
        canApprove && i.canRespond !== false ? (i.call?.arguments ?? {}) : {},
      status: "approval",
      canRespond: canApprove && i.canRespond !== false,
    }));
  const tools = Object.values(p.tools ?? {}).map((t) => ({
    turnId: String(t.turnId ?? t.runId),
    executionId: String(t.data.executionId ?? t.data.callId),
    callId: t.data.callId as string | undefined,
    toolRecovery: t.data.toolRecovery as ToolRecovery | undefined,
    name: String(t.data.name),
    ...(t.data.deviceId && { deviceId: String(t.data.deviceId) }),
    status: String(t.data.status).toLowerCase(),
    args: t.data.arguments,
    result: messageText(t.data),
  }));
  const turns = runs.map((r) => {
    const input = p.messages?.[r.inputMessageId];
    const status =
      r.status === "CANCELLED" ? "canceled" : r.status.toLowerCase();
    return {
      turnId: r.runId,
      ...(r.placement && { placement: r.placement }),
      author: view.authors?.[r.runId],
      threadId: r.thread.threadId,
      input: String(
        input?.text ?? messageText(input?.message) ?? r.inputText ?? "",
      ),
      status,
      output: messageText(r.output),
      error: r.error,
      revision: r.revision,
      inputRevision: r.inputRevision,
      waiting: r.waiting,
      cancellationRequested: r.cancellationRequested,
    };
  });
  const notes = Object.values(p.messages ?? {})
    .filter((m) => m.inputKind === "steer" || m.inputKind === "inject")
    .sort((a, b) => Number(a.sequence) - Number(b.sequence))
    .map((m) => ({
      id: m.messageId,
      turnId: m.turnId,
      text: m.text ?? messageText(m.message),
    }));
  return {
    sessionId: view.id,
    ...(view.snapshot.windowSize && {
      windowSize: view.snapshot.windowSize,
      historyCursor: view.snapshot.historyCursor,
    }),
    ...(view.snapshot.origin && { origin: view.snapshot.origin }),
    ...(view.snapshot.placement && { placement: view.snapshot.placement }),
    ...(view.executionEngine ? { executionEngine: view.executionEngine } : {}),
    ...(view.executionResources
      ? { executionResources: view.executionResources }
      : {}),
    deviceId: view.deviceId,
    collaborative: view.collaborative,
    teamwork: view.teamwork,
    role: view.role,
    agentId: view.agentId,
    version: view.resource.agentVersion ?? 0,
    title: view.metadata.title || view.id,
    createdAt: view.createdAt,
    lifecycle: view.lifecycle,
    sequence,
    cursor,
    threads: Object.values(p.threads ?? {}).map((thread) => ({
      threadId: String(thread.threadId),
      observable: thread.observable as ObservableState | undefined,
    })),
    turns,
    tools,
    interactions,
    notes,
  };
}
const cursorError = () =>
  new Fault("RESYNC", "Session stream needs a fresh snapshot", 410);
async function checkResponse(res: Response) {
  if (res.ok) return res;
  const body = (await res.json().catch(() => ({}))) as Data;
  throw new Fault(
    body.error?.code ?? body.code ?? "HTTP",
    body.error?.message ??
      body.message ??
      (typeof body.error === "string" ? body.error : "HTTP " + res.status),
    res.status,
  );
}
async function request<T>(path: string, init: RequestInit): Promise<T> {
  const res = await checkResponse(
    await fetch(path, {
      ...init,
      redirect: "error",
      signal: init.signal ?? AbortSignal.timeout(30000),
    }),
  );
  if (res.status === 204) return undefined as T;
  if (!res.headers.get("content-type")?.includes("json"))
    throw new Fault("PROTOCOL", "Expected Managed Agents JSON response");
  return res.json() as Promise<T>;
}
export interface PersonalDevice {
  id: string;
  name: string;
  online: boolean;
  lastSeen: number;
  pending: number;
  capabilities: string[];
}
export interface DeviceJob {
  tool: "device_read_file";
  path: string;
  jobId: string;
  lease: string;
  expiresAt: number;
}
export type DeviceResult =
  { content: string; error?: never } | { error: string; content?: never };

export function checkDeviceEndpoint(endpoint: string) {
  const url = new URL(endpoint);
  if (url.username || url.password || url.search || url.hash)
    throw Error("Device endpoint must not contain credentials or query data");
  if (
    url.protocol !== "https:" &&
    !(
      url.protocol === "http:" &&
      ["localhost", "127.0.0.1", "[::1]"].includes(url.hostname)
    )
  )
    throw Error("Device connections require HTTPS or loopback");
}

export function checkDeviceCredential(endpoint: string, token: string) {
  checkDeviceEndpoint(endpoint);
  if (!token.startsWith("hands_"))
    throw Error("A device credential is required");
}

// A paired process has no account or session-management operations.
export class DeviceHandsClient {
  constructor(
    private endpoint: string,
    private token: string,
  ) {
    checkDeviceCredential(endpoint, token);
  }
  private send<T>(body: Data) {
    return request<T>(
      this.endpoint.replace(/\/$/, "") + "/api/user/device-hands",
      {
        method: "POST",
        signal: AbortSignal.timeout(10000),
        headers: {
          Authorization: "Bearer " + this.token,
          "Content-Type": "application/json",
        },
        body: JSON.stringify(body),
      },
    );
  }
  async claim() {
    return (await this.send<{ job?: DeviceJob }>({ action: "claim" })).job;
  }
  renew({ jobId, lease }: DeviceJob) {
    return this.send<{ expiresAt: number }>({ action: "renew", jobId, lease });
  }
  finish({ jobId, lease }: DeviceJob, result: DeviceResult) {
    return this.send<{ ok: boolean }>({
      ...result,
      action: "finish",
      jobId,
      lease,
    });
  }
}
export interface TaskRef {
  rootRunId: string;
  sessionId: string;
  runId: string;
}
export interface ManagedTask extends TaskRef {
  parentId?: string;
  parentRunId?: string;
  worker: string;
  detached: boolean;
  status: string;
  output?: unknown;
  error?: string;
  pending: {
    id: string;
    kind: string;
    canRespond?: boolean;
    call?: { name: string; arguments?: Data };
  }[];
  reportRunId?: string;
}
export interface TaskTree {
  tasks: ManagedTask[];
  succeeded: number;
  failed: number;
  cancelled: number;
  active: number;
  pending: number;
}
export interface RecentSession {
  sessionId: string;
  title: string;
  agentId: string;
  version: number;
  lifecycle: string;
  createdAt: number;
  updatedAt: number;
  collaborative?: boolean;
  teamwork?: boolean;
  role?: SessionMembers["role"];
  unread: boolean;
  unreadCount: number;
}
export interface IndexQuery {
  q?: string;
  after?: string;
  limit?: number;
  sharedOnly?: boolean;
}
export interface TaskQuery extends IndexQuery {
  filter?: "all" | "unread" | "pending" | "notifications";
  read?: string[];
  notifications?: boolean;
}
export interface Delivery {
  id: string;
  runId: string;
  sessionId: string;
  attempts: number;
  channel: string;
  state:
    | "WAITING"
    | "RETRY"
    | "LEASED"
    | "FAILED"
    | "UNCERTAIN"
    | "SUPPRESSED"
    | "DELIVERED";
  createdAt: number;
  deliveredAt?: number;
  receipt?: string;
  nextAttempt?: number;
  leaseUntil?: number;
}
export interface DeliveryClaim extends Delivery {
  lease?: string;
  summary?: string;
  link?: string;
}
export type DeliveryResult =
  { receipt: string } | { failed: true } | { uncertain: true };
export interface BusinessNotice {
  id: string;
  issueId?: string;
  approvalId?: string;
  title: string;
  type: string;
  read: boolean;
  needsAction: boolean;
  createdAt: string;
  resolvedAt?: string;
}
export interface ManagedNotice {
  issueId?: string;
  reason?: string;
  channel?: string;
  deliveryId?: string;
  updatedAt: number;
  title: string;
  id: string;
  sessionId: string;
  rootRunId: string;
  taskId: string;
  runId: string;
  worker: string;
  status: string;
  interactionId?: string;
  canRespond: boolean;
  unread: boolean;
}
export interface SessionInbox {
  items: ManagedNotice[];
  notifications: boolean;
  nextCursor?: string;
}
export type TriggerSpec =
  | { kind: "once"; at: number; input: string }
  | { kind: "interval"; at: number; everyMs: number; input: string }
  | { kind: "event"; input: string };
export interface ManagedTrigger {
  id: string;
  kind: TriggerSpec["kind"];
  input: string;
  nextAt: number;
  everyMs: number;
  state: "active" | "disabled" | "completed" | "blocked";
  lastAt?: number;
  lastRunId?: string;
}
export class ManagedAgentClient {
  readonly endpoint: string;
  constructor(
    endpoint: string,
    private token: Token,
    readonly space: Pick<Space, "tenant" | "name">,
  ) {
    this.endpoint = endpoint.replace(/\/$/, "");
    if (!space.tenant || !space.name)
      throw new Fault("SCOPE", "Choose an authorized namespace");
  }
  static login(endpoint: string, username: string, password: string) {
    return request<{ token: string; username: string; userId: string }>(
      endpoint.replace(/\/$/, "") + "/api/auth/login",
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ username, password }),
      },
    );
  }
  static async spaces(endpoint: string, token: Token) {
    const access = typeof token === "string" ? token : await token();
    const result = await request<{ namespaces: Space[] }>(
      endpoint.replace(/\/$/, "") + "/api/v1/me/scope",
      { headers: { Authorization: "Bearer " + access } },
    );
    return result.namespaces;
  }
  static async connect(
    endpoint: string,
    token: Token,
    scope: { tenant?: string; namespace?: string } = {},
  ) {
    const matches = (await this.spaces(endpoint, token)).filter(
      (n) =>
        (!scope.tenant || n.tenant === scope.tenant) &&
        (scope.namespace ? n.name === scope.namespace : n.kind === "personal"),
    );
    if (matches.length !== 1)
      throw new Fault(
        "SCOPE",
        "Choose an authorized tenant and namespace explicitly",
        403,
      );
    return new ManagedAgentClient(endpoint, token, matches[0]);
  }
  async headers() {
    return {
      Authorization:
        "Bearer " +
        (typeof this.token === "string" ? this.token : await this.token()),
      "X-Managed-Agents-Tenant": this.space.tenant,
      "X-Managed-Agents-Namespace": this.space.name,
    };
  }
  async call<T>(
    path: string,
    body?: Data,
    key?: string,
    signal?: AbortSignal,
    method: "GET" | "POST" | "PUT" | "PATCH" | "DELETE" = body ? "POST" : "GET",
  ) {
    if (!/^\/(v1|api)\//.test(path))
      throw new Fault("PATH", "Invalid platform path");
    return request<T>(this.endpoint + path, {
      method,
      signal,
      headers: {
        ...(await this.headers()),
        ...(body
          ? {
              "Content-Type": "application/json",
              "Idempotency-Key": key || crypto.randomUUID(),
            }
          : {}),
      },
      body: body ? JSON.stringify(body) : undefined,
    });
  }
  spaces() {
    return ManagedAgentClient.spaces(this.endpoint, this.token);
  }
  logout() {
    return this.call("/api/auth/logout", {});
  }
  async agents() {
    const params = new URLSearchParams({
      tenant: this.space.tenant,
      namespace: this.space.name,
    });
    const response = await this.call<{ items: ManagedAgent[] }>(
      "/api/v1/agents?" + params,
    );
    return (response.items ?? []).filter(
      (a) =>
        a.status === "active" &&
        a.tenant === this.space.tenant &&
        a.namespace === this.space.name,
    );
  }
  environments() {
    return this.call<{ id: string; name: string; type: string }[]>(
      "/api/environments",
    );
  }
  createAgent(
    definition: Data & {
      name: string;
      harness?: never;
      harnessVersion?: never;
    },
    key?: string,
  ) {
    return this.call<{ agent: ManagedAgent }>(
      "/api/v1/agents",
      {
        tenant: this.space.tenant,
        namespace: this.space.name,
        agentKey: definition.agentKey ?? "personal-" + crypto.randomUUID(),
        displayName: definition.name,
        ownerType: "user",
        binding: { kind: "managed", priority: 100 },
        definition,
      },
      key,
    );
  }
  async defaultAgent(agents?: ManagedAgent[]) {
    const options = agents ?? (await this.agents());
    return (
      options.find((a) => a.agentKey === PERSONAL_AGENT) ??
      (options.length === 1 ? options[0] : undefined)
    );
  }
  async resolveAgentId() {
    const agents = await this.agents();
    const selected = await this.defaultAgent(agents);
    if (selected) return selected.id;
    if (
      !agents.length &&
      (await this.spaces()).some(
        (s) =>
          s.name === this.space.name &&
          s.tenant === this.space.tenant &&
          s.kind === "personal",
      )
    )
      return (await this.ensurePersonalAgent()).agent.id;
    throw new Fault("AGENT", "Choose an Agent explicitly");
  }
  async ensurePersonalAgent(
    options: {
      name?: string;
      model?: string;
      environmentId?: string;
      system?: string;
    } = {},
  ) {
    const space = (await this.spaces()).find(
      (s) => s.name === this.space.name && s.tenant === this.space.tenant,
    );
    if (space?.kind !== "personal")
      throw new Fault("SCOPE", "Choose your personal space", 403);
    const name = options.name?.trim() || "Personal Agent";
    return this.call<AgentPublication>("/api/v1/agents", {
      personalDefaults: true,
      tenant: this.space.tenant,
      namespace: this.space.name,
      agentKey: PERSONAL_AGENT,
      displayName: name,
      ownerType: "user",
      binding: { kind: "managed", priority: 100 },
      definition: {
        name,
        model: options.model || "default",
        system: options.system || "",
        defaultEnvironmentId: options.environmentId,
      },
    });
  }
  async definition(id: string) {
    return (
      await this.call<{ definition: ManagedDefinition }>(
        "/api/v1/agents/" + segment(id) + "/definition",
      )
    ).definition;
  }
  agentVersions(id: string) {
    return this.call<{ versions: Data[] }>(
      "/api/v1/agents/" + segment(id) + "/versions",
    );
  }
  agentVersion(id: string, version: number) {
    return this.call<Data>(
      "/api/v1/agents/" + segment(id) + "/versions/" + segment(String(version)),
    );
  }
  updateDefinition(id: string, definition: ManagedDefinition) {
    const {
      version,
      name,
      description,
      system,
      model,
      maxIters,
      tools,
      mcpServers,
      skills,
      multiagent,
      workspaceId,
      workspaceBinding,
      defaultEnvironmentId,
      defaultMemoryStoreIds,
      defaultVaultIds,
    } = definition;
    return this.call<AgentPublication>(
      "/api/v1/agents/" + segment(id) + "/definition",
      {
        version,
        name,
        description,
        system,
        model,
        maxIters,
        tools,
        mcpServers,
        skills,
        multiagent,
        workspaceId,
        workspaceBinding,
        defaultEnvironmentId,
        defaultMemoryStoreIds,
        defaultVaultIds,
      },
      undefined,
      undefined,
      "PATCH",
    );
  }
  async adoptWorkspace(
    agentId: string,
    workspaceId: string,
    revision: number,
    expectedVersion: number,
  ) {
    const definition = await this.definition(agentId);
    if (definition.version !== expectedVersion)
      throw new Fault("VERSION", "Agent changed. Reload before applying.", 409);
    if (!Number.isSafeInteger(revision) || revision < 1)
      throw new Fault("VERSION", "Choose a published Workspace revision");
    const binding = definition.workspaceBinding;
    return this.updateDefinition(agentId, {
      ...definition,
      workspaceId,
      workspaceBinding: {
        version: revision,
        overrides: binding?.overrides ?? [],
        instructions: binding
          ? (binding.instructions ?? "")
          : definition.system,
      },
    });
  }
  workspaces() {
    return this.call<ManagedWorkspaceInfo[]>("/api/workspaces");
  }
  createWorkspace(name: string, description = "") {
    return this.call<ManagedWorkspaceInfo>("/api/workspaces", {
      name,
      description,
      tools: [
        {
          type: "agent_toolset",
          defaultConfig: { enabled: false },
          configs: [
            {
              name: "memory",
              enabled: true,
              permissionPolicy: { type: "always_allow" },
            },
          ],
        },
      ],
      skills: [],
      mcpServers: [],
    });
  }
  workspace(id: string) {
    return new ManagedWorkspace(this, id);
  }
  stores() {
    return this.call<MemoryStoreInfo[]>("/api/memory-stores");
  }
  createStore(name: string, description = "") {
    return this.call<MemoryStoreInfo>("/api/memory-stores", {
      name,
      description,
    });
  }
  memory(id: string) {
    return new ManagedMemoryStore(this, id);
  }
  activeTools(id: string) {
    return this.call<{ tools: { name: string; source: string }[] }>(
      "/api/agents/" + segment(id) + "/tools/active",
    );
  }
  mcpCatalog(id: string) {
    return this.call<Data[]>(
      "/api/agents/" + segment(id) + "/tools/catalog/mcp-servers",
    );
  }
  devices() {
    return this.call<PersonalDevice[]>("/api/user/devices");
  }
  pairDevice(name: string) {
    checkDeviceEndpoint(this.endpoint);
    return this.call<{ id: string; token: string }>("/api/user/devices", {
      name,
    });
  }
  revokeDevice(id: string) {
    return this.call<void>(
      "/api/user/devices/" + segment(id),
      undefined,
      undefined,
      undefined,
      "DELETE",
    );
  }
  async createSession(opts: {
    deviceId?: string;
    collaborative?: boolean;
    teamwork?: boolean;
    agentId: string;
    title?: string;
    version?: number;
    environmentId?: string;
    metadata?: Record<string, string>;
    requestId?: string;
  }) {
    const { agentId, version, requestId, ...rest } = opts;
    if (!agentId) throw new Fault("AGENT", "Select an agent");
    const v = await this.call<ManagedView>(
      "/v1/sessions",
      {
        ...rest,
        ...(opts.teamwork ? { collaborative: true } : {}),
        agent:
          version === undefined
            ? agentId
            : { type: "agent", id: agentId, version },
      },
      requestId,
    );
    return this.open(v.id);
  }
  open(id: string) {
    return new ManagedSession(this, id);
  }
  async list(after?: string, lifecycle: LifecycleFilter = "active") {
    const query = new URLSearchParams({
      limit: "100",
      summary: "true",
      ...(after ? { after } : {}),
    });
    const page = await this.call<{
      data: ManagedView[];
      nextCursor: string | null;
    }>("/v1/sessions?" + query);
    if (page.nextCursor && page.nextCursor === after)
      throw new Fault("CURSOR", "Session cursor did not advance");
    return {
      items: page.data
        .filter((v) => lifecycle === "all" || v.lifecycle === lifecycle)
        .map((v) => ({
          sessionId: v.id,
          collaborative: v.collaborative,
          teamwork: v.teamwork,
          role: v.role,
          agentId: v.agentId,
          title: v.metadata.title || v.id,
          version: v.resource.agentVersion ?? 0,
          lifecycle: v.lifecycle,
          createdAt: v.createdAt,
        })),
      nextCursor: page.nextCursor ?? undefined,
    };
  }
  recent(
    options: IndexQuery & {
      lifecycle?: LifecycleFilter;
      agentId?: string;
      filter?: "all" | "unread";
    } = {},
    signal?: AbortSignal,
  ) {
    return this.call<{ items: RecentSession[]; nextCursor?: string }>(
      "/v1/sessions/inbox",
      { ...options, view: "recent" },
      undefined,
      signal,
    );
  }
  inboxPage(options: TaskQuery = {}, signal?: AbortSignal) {
    return this.call<SessionInbox>(
      "/v1/sessions/inbox",
      { ...options, view: "tasks" },
      undefined,
      signal,
    );
  }
  private businessScope() {
    return new URLSearchParams({
      tenant: this.space.tenant,
      namespace: this.space.name,
    });
  }
  businessInbox(
    options: {
      cursor?: string;
      limit?: number;
      view?: "action" | "all" | "attention" | "unread";
    } = {},
    signal?: AbortSignal,
  ) {
    const q = this.businessScope();
    q.set("view", options.view ?? "action");
    if (options.cursor) q.set("cursor", options.cursor);
    if (options.limit) q.set("limit", String(options.limit));
    return this.call<{
      items: BusinessNotice[];
      nextCursor: string;
      hasMore: boolean;
    }>("/api/v1/inbox?" + q, undefined, undefined, signal);
  }
  readBusinessNotice(id: string) {
    return this.call<{ item: BusinessNotice }>(
      "/api/v1/inbox/" +
        encodeURIComponent(id) +
        "/read?" +
        this.businessScope(),
      {},
    );
  }
  // Each authority checks its own grants and owns its own continuation token.
  async unifiedInbox(
    options: TaskQuery & { businessCursor?: string } = {},
    signal?: AbortSignal,
  ) {
    const { businessCursor, ...tasks } = options;
    const [page, business] = await Promise.all([
      this.inboxPage(tasks, signal),
      this.businessInbox(
        {
          cursor: businessCursor,
          limit: tasks.limit,
          view: tasks.filter === "unread" ? "unread" : "action",
        },
        signal,
      ),
    ]);
    return { ...page, business };
  }
  async inbox(
    options: { read?: string[]; notifications?: boolean } = {},
    signal?: AbortSignal,
  ): Promise<Omit<SessionInbox, "nextCursor">> {
    // The service accepts up to 1,000 read receipts per request.
    while (options.read && options.read.length > 1000) {
      await this.inbox({ read: options.read.slice(0, 1000) }, signal);
      options = { ...options, read: options.read.slice(1000) };
    }
    const items: ManagedNotice[] = [];
    let after: string | undefined;
    let notifications = true;
    do {
      const page: SessionInbox = await this.call<SessionInbox>(
        "/v1/sessions/inbox",
        { ...options, after },
        undefined,
        signal,
      );
      items.push(...page.items);
      notifications = page.notifications;
      after = page.nextCursor;
    } while (after);
    items.sort(
      (a, b) =>
        Number(!!b.interactionId) - Number(!!a.interactionId) ||
        Number(b.unread) - Number(a.unread),
    );
    return { items, notifications };
  }
  async sessions(lifecycle: LifecycleFilter = "active") {
    const items: Awaited<ReturnType<typeof this.list>>["items"] = [];
    let after: string | undefined;
    do {
      const page = await this.list(after, lifecycle);
      items.push(...page.items);
      after = page.nextCursor;
    } while (after);
    return items.sort((a, b) => b.createdAt - a.createdAt);
  }
}
export type { ExecutionPlacement, PlacementView } from "@agentrt/runtime-sdk";

export class ManagedSession {
  private path: string;
  constructor(
    readonly client: ManagedAgentClient,
    readonly sessionId: string,
  ) {
    this.path = "/v1/sessions/" + segment(sessionId);
  }
  view(signal?: AbortSignal, windowSize?: number) {
    if (
      windowSize !== undefined &&
      (!Number.isInteger(windowSize) || windowSize < 1 || windowSize > 250)
    )
      throw Error("windowSize must be 1..250");
    return this.client.call<ManagedView>(
      this.path + (windowSize ? "?windowSize=" + windowSize : ""),
      undefined,
      undefined,
      signal,
    );
  }
  async snapshot(signal?: AbortSignal, windowSize?: number) {
    const view = await this.view(signal, windowSize);
    if (
      view.id !== this.sessionId ||
      (view.namespace !== this.client.space.name &&
        !(view.collaborative === true && view.role)) ||
      view.tenant !== this.client.space.tenant ||
      view.snapshot.session.sessionId !== this.sessionId
    )
      throw new Fault("SCOPE", "Unexpected session scope", 403);
    return projectSession(view);
  }
  request<T = Data>(operation: string, payload: Data = {}, requestId?: string) {
    return this.client.call<T>(
      this.path + "/requests",
      { operation, payload },
      requestId,
    );
  }
  placement() {
    return this.request<PlacementView>("placement");
  }
  configurePlacement(
    view: PlacementView,
    next: {
      harnessDevice?: string | null;
      tools?: Record<string, string | null>;
    },
    key?: string,
  ) {
    const tools = { ...view.tools };
    for (const [name, value] of Object.entries(next.tools ?? {})) {
      if (!view.availableTools.includes(name))
        throw new Fault("UNSUPPORTED", "Tool cannot be moved to a device");
      if (value === null) delete tools[name];
      else tools[name] = value;
    }
    const harnessDevice =
      next.harnessDevice === undefined
        ? (view.harnessDevice ?? null)
        : next.harnessDevice;
    const confirmDevices = Object.fromEntries(
      view.devices.map((peer) => [peer.deviceId, peer.confirmation]),
    );
    return this.request<ExecutionPlacement>(
      "configurePlacement",
      {
        expectedPlacementRevision: view.revision,
        harnessDevice,
        tools,
        confirmDevices,
      },
      key,
    );
  }
  deliveries(after?: string) {
    return this.request<{ items: Delivery[]; nextCursor: string }>(
      "deliveries",
      { after },
    );
  }
  retryDelivery(
    { id, runId, attempts }: Pick<Delivery, "id" | "runId" | "attempts">,
    requestId?: string,
  ) {
    return this.request<Delivery>(
      "retryDelivery",
      { id, runId, attempts },
      requestId,
    );
  }
  claimDelivery(runId: string) {
    return this.request<DeliveryClaim>("claimDelivery", { runId });
  }
  ackDelivery(runId: string, lease: string, result: DeliveryResult) {
    return this.request<Delivery>("ackDelivery", { runId, lease, ...result });
  }
  teamAudit() {
    return this.request<TeamDecision[]>("teamAudit", {});
  }
  reconcileTask(decision: TeamDecision, requestId?: string) {
    const { executionId, revision } = decision;
    return this.taskCommand(
      "reconcileTask",
      decision,
      { executionId, revision },
      requestId,
    );
  }
  reauthorizeTask(decision: TeamDecision, requestId?: string) {
    const { executionId, revision } = decision;
    return this.taskCommand(
      "reauthorizeTask",
      decision,
      { executionId, revision },
      requestId,
    );
  }
  retryTask(task: TaskRef, requestId?: string) {
    return this.taskCommand("retryTask", task, {}, requestId);
  }
  taskTree(runId?: string) {
    return this.request<TaskTree>("taskTree", { runId });
  }
  private taskCommand(
    operation: string,
    task: TaskRef,
    payload: Data,
    requestId?: string,
  ) {
    const { rootRunId, sessionId, runId } = task;
    return this.request(
      operation,
      { rootRunId, sessionId, runId, ...payload },
      requestId,
    );
  }
  respondTask(
    task: TaskRef,
    interactionId: string,
    response: boolean,
    requestId?: string,
  ) {
    return this.taskCommand(
      "respondTask",
      task,
      { interactionId, response },
      requestId,
    );
  }
  steerTask(task: TaskRef, input: string, requestId?: string) {
    return this.taskCommand("steerTask", task, { input }, requestId);
  }
  cancelTask(task: TaskRef, requestId?: string) {
    return this.taskCommand("cancelTask", task, {}, requestId);
  }
  triggers() {
    return this.request<ManagedTrigger[]>("triggers", {});
  }
  createTrigger(spec: TriggerSpec, requestId?: string) {
    return this.request<ManagedTrigger>(
      "createTrigger",
      { ...spec },
      requestId,
    );
  }
  disableTrigger(id: string, requestId?: string) {
    return this.request<ManagedTrigger>("disableTrigger", { id }, requestId);
  }
  fireTrigger(id: string, eventId: string, text = "", requestId?: string) {
    return this.request<{ runId: string }>(
      "fireTrigger",
      { id, eventId, text },
      requestId,
    );
  }
  members() {
    return this.request<SessionMembers>("members");
  }
  invite(
    username: string,
    role: SharedRole,
    expiresAt?: number,
    requestId?: string,
  ) {
    return this.request<{ user: string }>(
      "invite",
      { username, role, expiresAt },
      requestId,
    );
  }
  revoke(user: string, requestId?: string) {
    return this.request<{ ok: boolean }>("revoke", { user }, requestId);
  }
  async connectChannel(
    channel: string,
    subject: string,
    expiresAt?: number,
    requestId?: string,
  ): Promise<ChannelBinding> {
    checkDeviceEndpoint(this.client.endpoint);
    const binding = await this.request<{
      id: string;
      token: string;
      expiresAt: number;
    }>("connectChannel", { channel, subject, expiresAt }, requestId);
    return {
      ...binding,
      endpoint: this.client.endpoint,
      tenant: this.client.space.tenant,
      sessionId: this.sessionId,
      channel,
      subject,
    };
  }
  disconnectChannel(id: string, requestId?: string) {
    return this.request<{ ok: boolean }>(
      "disconnectChannel",
      { id },
      requestId,
    );
  }
  capabilities(signal?: AbortSignal) {
    return this.client.call<ManagedCapabilities>(
      this.path + "/requests",
      { operation: "capabilities", payload: {} },
      undefined,
      signal,
    );
  }
  async bootstrap(signal?: AbortSignal) {
    const [snapshot, capabilities] = await Promise.all([
      this.snapshot(signal),
      this.capabilities(signal),
    ]);
    return { snapshot, capabilities };
  }
  receipt(requestId: string) {
    return this.request<{
      requestId: string;
      status: string;
      result?: Data;
      runId?: string;
    }>("receipt", { requestId });
  }
  listMessages(cursor?: string, limit = 100) {
    return this.request<ManagedPage<ManagedMessage>>("history", {
      cursor,
      limit,
    });
  }
  history(
    cursor?: string,
    limit = 100,
    direction: "forward" | "backward" = "forward",
  ) {
    return direction === "forward"
      ? this.listMessages(cursor, limit)
      : this.request<ManagedPage<ManagedMessage>>("history", {
          cursor,
          limit,
          direction,
        });
  }
  listEvents(cursor?: string, limit = 200) {
    return this.client.call<{
      events: ManagedEvent[];
      cursor: string;
      highWatermark: string;
    }>(
      this.path +
        "/events?" +
        new URLSearchParams({
          limit: String(limit),
          ...(cursor ? { cursor } : {}),
        }),
    );
  }
  listRuns(cursor?: string, limit = 100) {
    return this.request<ManagedPage<ManagedRun>>("runs", { cursor, limit });
  }
  jobs(parentId?: string, cursor?: string, limit = 100, jobId?: string) {
    return this.request<ManagedPage<ManagedJob>>("jobs", {
      parentId,
      cursor,
      limit,
      jobId,
    });
  }
  evaluation(runId: string) {
    return this.request<EvaluationTrace>("evaluation", { runId });
  }
  editQueued(
    runId: string,
    expectedInputRevision: number,
    input: string,
    key?: string,
  ) {
    return this.request(
      "editQueued",
      { runId, expectedInputRevision, input },
      key,
    );
  }
  withdrawQueued(runId: string, expectedInputRevision: number, key?: string) {
    return this.request(
      "withdrawQueued",
      { runId, expectedInputRevision },
      key,
    );
  }
  cancelBatch(runIds: string[], key?: string, threadId?: string) {
    return this.request<{ turnIds: string[]; requestId: string }>(
      "cancelBatch",
      { runIds, threadId },
      key,
    );
  }
  controlJob(
    job: Pick<ManagedJob, "jobId" | "threadId">,
    command:
      | { action: "cancel" | "pause" }
      | { action: "steer"; input: string }
      | { action: "resume"; expectedRevision: number },
    key?: string,
  ) {
    const { action, ...fields } = command;
    if (!["steer", "pause", "cancel", "resume"].includes(action))
      throw new Fault("INPUT", "Unsupported job control");
    return this.request(
      action,
      { ...fields, runId: job.jobId, threadId: job.threadId },
      key,
    );
  }
  interactions(runId: string) {
    return this.request<Data[]>("interactions", { runId });
  }
  async rename(title: string, key?: string) {
    if (!title.trim()) throw new Fault("INPUT", "Enter a title");
    const view = await this.view();
    return this.request<ManagedView>(
      "metadata",
      { ...view.metadata, title: title.trim() },
      key,
    );
  }
  lifecycle(state: "active" | "archived" | "deleted", key?: string) {
    return this.request<ManagedView>("lifecycle", { state }, key);
  }
  checkpoints(after = 0, limit = 100) {
    return this.request<ManagedCheckpoint[]>("checkpoints", { after, limit });
  }
  restore(position: number, expectedPosition: number, key?: string) {
    return this.request("restore", { position, expectedPosition }, key);
  }
  async fork(position: number, key?: string) {
    const view = await this.request<ManagedView>("fork", { position }, key);
    return this.client.open(view.id);
  }
  convertQueuedToSteer(
    sourceRunId: string,
    targetRunId: string,
    expectedInputRevision: number,
    key?: string,
  ) {
    return this.request(
      "convertQueuedToSteer",
      { sourceRunId, targetRunId, expectedInputRevision },
      key,
    );
  }
  inject(runId: string, input: string, key?: string) {
    return this.request("inject", { runId, input }, key);
  }
  signal(runId: string, name: string, value: unknown, key?: string) {
    return this.request("signal", { runId, key: name, value }, key);
  }
  withdraw(runId: string, signalId: string, key?: string) {
    return this.request("withdraw", { runId, signalId }, key);
  }
  resume(runId: string, expectedRevision: number, key?: string) {
    return this.request("resume", { runId, expectedRevision }, key);
  }
  usage(runId?: string) {
    return this.request<{
      modelCalls: number;
      logicalModelCalls?: number;
      modelAttempts?: number;
      unmeteredAttempts?: number;
      unpricedAttempts?: number;
      inputTokens?: number;
      outputTokens?: number;
      modelCostMicros?: number;
      toolCalls?: number;
      toolAttempts?: number;
      toolCostMicros?: number;
      team?: TeamDecision["budget"];
    }>("usage", { runId });
  }
  budget() {
    return this.request<{ revision: number; maxModelCalls: number }>("budget");
  }
  setBudget(maxModelCalls: number, expectedRevision: number, key?: string) {
    return this.request("budget.set", { maxModelCalls, expectedRevision }, key);
  }
  files(after?: string, limit = 100) {
    return this.request<{ data: ManagedFile[]; nextCursor: string | null }>(
      "files",
      { after, limit },
    );
  }
  file(id: string) {
    return this.request<ManagedFile>("file.get", { id });
  }
  artifact(id: string) {
    return this.request<ManagedArtifact>("artifact.get", { id });
  }
  deleteArtifact(id: string, key?: string) {
    return this.request("artifact.delete", { id }, key);
  }
  async submit(
    input: string,
    options: {
      requestId?: string;
      maxModelCalls?: number;
      maxTokensPerTurn?: number;
      expectedPlacementRevision?: number;
    } = {},
  ) {
    if (!input.trim()) throw new Fault("INPUT", "Enter a message");
    const requestId = options.requestId || crypto.randomUUID();
    let receipt: ManagedReceipt;
    try {
      receipt = await this.request<ManagedReceipt>(
        "submit",
        {
          input,
          maxModelCalls: options.maxModelCalls,
          maxTokensPerTurn: options.maxTokensPerTurn,
          expectedPlacementRevision: options.expectedPlacementRevision,
        },
        requestId,
      );
    } catch (error) {
      // HTTP conflicts are authoritative. For a lost response, never re-send blindly.
      if (error instanceof Fault && error.status < 500) throw error;
      const known = await this.receipt(requestId).catch(() => undefined);
      if (known?.result?.requestId !== requestId || !known?.result?.runId)
        throw new Fault(
          "UNCERTAIN",
          "Submission unconfirmed. Check receipt " + requestId,
          503,
        );
      receipt = { requestId, runId: known.result.runId };
    }
    return { ...receipt, turnId: receipt.runId };
  }
  run(runId: string) {
    return this.request<ManagedRun>("run", { runId });
  }
  steer(runId: string, input: string, key?: string) {
    return this.request("steer", { runId, input }, key);
  }
  cancel(runId: string, key?: string) {
    return this.request("cancel", { runId }, key);
  }
  respond(
    runId: string,
    interactionId: string,
    response: unknown,
    key?: string,
  ) {
    return this.request("respond", { runId, interactionId, response }, key);
  }
  approve(
    runId: string,
    interactionId: string,
    approved: boolean,
    key?: string,
  ) {
    return this.respond(runId, interactionId, approved, key);
  }
  upload(
    name: string,
    base64: string,
    mediaType = "application/octet-stream",
    key?: string,
  ) {
    return this.request<ManagedFile>(
      "file.put",
      { name, base64, mediaType },
      key,
    );
  }
  download(id: string) {
    return this.request<ManagedFile & { base64: string }>("file.content", {
      id,
    });
  }
  publish(fileId: string, key?: string) {
    return this.request<ManagedArtifact>("artifact.publish", { fileId }, key);
  }
  artifacts(cursor?: string) {
    return this.request<{ data: ManagedArtifact[]; nextCursor: string | null }>(
      "artifacts",
      { after: cursor },
    );
  }
  private async collect<T>(
    load: (
      cursor?: string,
    ) => Promise<{ data: T[]; nextCursor: string | null }>,
  ) {
    const items: T[] = [];
    const seen = new Set<string>();
    let cursor: string | undefined;
    do {
      const page = await load(cursor);
      items.push(...page.data);
      cursor = page.nextCursor || undefined;
      if (cursor && seen.has(cursor))
        throw new Fault("CURSOR", "File cursor did not advance");
      if (cursor) seen.add(cursor);
    } while (cursor);
    return items;
  }
  allFiles() {
    return this.collect((cursor) => this.files(cursor));
  }
  allArtifacts() {
    return this.collect((cursor) => this.artifacts(cursor));
  }
  watchState(
    threadId = "main",
    options: Pick<
      ManagedStreamOptions,
      "signal" | "reconnect" | "onConnection"
    > = {},
  ) {
    return followState(threadId, () =>
      this.watch({ ...options, fromSnapshot: true }),
    );
  }
  async *watch(
    options: ManagedStreamOptions = {},
  ): AsyncGenerator<ManagedUpdate> {
    const { signal, onConnection } = options;
    if (options.cursor && /[\r\n]/.test(options.cursor))
      throw new Fault("CURSOR", "Invalid cursor");
    let { cursor, fromSnapshot } = options;
    let sequence =
      options.sequence === undefined ? undefined : BigInt(options.sequence);
    let retries = 0;
    while (!signal?.aborted) {
      try {
        if (fromSnapshot) {
          const snapshot = await this.snapshot(signal, options.windowSize);
          cursor = snapshot.cursor;
          sequence = BigInt(snapshot.sequence);
          fromSnapshot = false;
          yield { type: "snapshot", snapshot };
        }
        const response = await checkResponse(
          await fetch(
            this.client.endpoint +
              this.path +
              "/events/stream" +
              (options.preview ? "?deltas=MESSAGE" : ""),
            {
              headers: {
                ...(await this.client.headers()),
                Accept: "text/event-stream",
                ...(cursor ? { "Last-Event-ID": cursor } : {}),
              },
              redirect: "error",
              signal,
            },
          ),
        );
        if (
          !response.body ||
          !response.headers.get("content-type")?.includes("text/event-stream")
        )
          throw new Fault("PROTOCOL", "Expected an event stream");
        onConnection?.("connected");
        for await (const frame of frames(response.body)) {
          if (frame.kind === "resync") throw cursorError();
          const event = frame.value;
          if (frame.kind === "error")
            throw new Fault(
              "STREAM",
              event.error?.message ?? "Session stream failed",
              event.status ?? 403,
            );
          if (
            !event.cursor &&
            !event.sequence &&
            ["message.started", "message.delta"].includes(frame.kind)
          ) {
            if (
              event.session?.sessionId &&
              event.session.sessionId !== this.sessionId
            )
              throw new Fault("SCOPE", "Unexpected preview scope", 403);
            if (options.preview) yield { type: "preview", preview: event };
            continue;
          }
          if (
            event.session?.sessionId !== this.sessionId ||
            event.schemaVersion !== "1" ||
            !event.eventId ||
            !event.cursor ||
            /[\r\n]/.test(event.cursor) ||
            typeof event.sequence !== "string" ||
            !/^[1-9]\d*$/.test(event.sequence)
          )
            throw new Fault("PROTOCOL", "Invalid session event");
          const next = BigInt(event.sequence);
          if (sequence !== undefined && next <= sequence) continue;
          if (sequence !== undefined && next !== sequence + 1n)
            throw cursorError();
          yield { type: "committed", event };
          retries = 0;
          sequence = next;
          cursor = event.cursor;
        }
        if (options.reconnect === false) return;
      } catch (err) {
        if (signal?.aborted) return;
        if (
          err instanceof Fault &&
          err.status === 410 &&
          options.reconnect !== false
        )
          fromSnapshot = true;
        else if (
          options.reconnect === false ||
          (!(err instanceof Fault) &&
            !(err instanceof TypeError) &&
            !(err instanceof DOMException)) ||
          (err instanceof Fault && err.status < 500 && err.status !== 429)
        )
          throw err;
      }
      onConnection?.("reconnecting");
      await delay(
        Math.min(8000, 250 * 2 ** Math.min(5, retries++)) *
          (0.75 + Math.random() * 0.25),
        signal,
      ).catch(() => {});
    }
  }
}
async function* frames(body: NonNullable<Response["body"]>) {
  const reader = body.pipeThrough(new TextDecoderStream()).getReader();
  let buffer = "";
  try {
    while (true) {
      const { value, done } = await reader.read();
      if (done) return;
      buffer = (buffer + value).replaceAll("\r\n", "\n");
      let end: number;
      while ((end = buffer.indexOf("\n\n")) >= 0) {
        const lines = buffer.slice(0, end).split("\n");
        buffer = buffer.slice(end + 2);
        const kind =
          lines
            .find((l) => l.startsWith("event:"))
            ?.slice(6)
            .trim() ?? "";
        const payload = lines
          .filter((l) => l.startsWith("data:"))
          .map((l) => l.slice(5).trimStart())
          .join("\n");
        if (kind === "resync") throw cursorError();
        if (payload) yield { kind, value: JSON.parse(payload) };
      }
      if (buffer.length > 16 * 1024 * 1024)
        throw new Fault("LIMIT", "Oversized event");
    }
  } finally {
    await reader.cancel().catch(() => {});
  }
}

/** A trusted channel adapter must authenticate inbound senders before delivery. */
export class ManagedChannel {
  readonly session: ManagedSession;
  constructor(private readonly binding: ChannelBinding) {
    checkDeviceEndpoint(binding.endpoint);
    if (!binding.token.startsWith("channel_"))
      throw Error("Expected a scoped channel credential");
    this.session = new ManagedAgentClient(binding.endpoint, binding.token, {
      tenant: binding.tenant,
      name: "channel",
    }).open(binding.sessionId);
  }
  private key(subject: string, id: string) {
    if (subject !== this.binding.subject)
      throw new Fault("SCOPE", "Channel sender differs", 403);
    if (!id.trim() || id.length > 160)
      throw new Fault("INPUT", "A stable external message ID is required");
    return "channel:" + this.binding.id + ":" + id;
  }
  // The provider must use the same delivery id on every retry. An ambiguous
  // send needs reconciliation unless the provider guarantees deduplication.
  async deliver(
    runId: string,
    send: (message: {
      id: string;
      summary: string;
      link?: string;
    }) => Promise<DeliveryResult>,
  ) {
    const grant = await this.session.claimDelivery(runId);
    if (!grant.lease || !grant.summary) return grant;
    let outcome: DeliveryResult;
    try {
      outcome = await send({
        id: grant.id,
        summary: grant.summary,
        link: grant.link,
      });
    } catch {
      outcome = { uncertain: true };
    }
    return this.session.ackDelivery(runId, grant.lease, outcome);
  }
  receive(subject: string, messageId: string, text: string) {
    return this.session.submit(text, {
      requestId: this.key(subject, messageId),
    });
  }
  decide(
    subject: string,
    messageId: string,
    runId: string,
    interactionId: string,
    approved: boolean,
  ) {
    return this.session.approve(
      runId,
      interactionId,
      approved,
      this.key(subject, messageId),
    );
  }
  watch(options: ManagedStreamOptions = { fromSnapshot: true }) {
    return this.session.watch(options);
  }
}
