import {
  AgentClient as RuntimeClient,
  Session as RuntimeSession,
  type Role,
  type Snapshot,
  type StreamOptions,
  type TransferPreview,
  type Data,
  canonical,
} from "@agentrt/runtime-sdk";
import {
  ManagedAgentClient,
  ManagedSession,
  type ManagedSnapshot,
  type PlacementView,
} from "./managed.js";
import type { Token } from "./shared.js";

export type { TransferPreview, SessionTransfer } from "@agentrt/runtime-sdk";
async function sha256(value: string) {
  const bytes = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(value),
  );
  return Array.from(new Uint8Array(bytes), (b) =>
    b.toString(16).padStart(2, "0"),
  ).join("");
}
export type Mode = "local" | "cloud";
export interface Connection {
  mode: Mode;
  endpoint: string;
  token: Token;
  tenant?: string;
  namespace?: string;
}
function referenceEndpoint(endpoint: string) {
  const url = new URL(endpoint);
  if (
    !["https:", "http:"].includes(url.protocol) ||
    url.username ||
    url.password ||
    url.hash ||
    url.search
  )
    throw Error(
      "A session reference requires an HTTP endpoint without credentials, query or fragment",
    );
  return endpoint;
}
/** Safe to copy into a link. Identity is checked when reopening the reference. */
export type SessionReference = {
  mode: Mode;
  endpoint: string;
  tenant?: string;
  namespace?: string;
  sessionId: string;
  threadId?: string;
};
export type StreamBookmark = {
  scope: string;
  sequence: string;
  cursor: string;
};
export type SessionOptions = {
  agentId?: string;
  title?: string;
  collaborative?: boolean;
  teamwork?: boolean;
  deviceId?: string;
};
export type ChatSnapshot = Pick<
  Snapshot,
  | "sessionId"
  | "origin"
  | "placement"
  | "cursor"
  | "windowSize"
  | "historyCursor"
  | "sequence"
  | "title"
  | "messages"
  | "threads"
  | "closed"
  | "role"
  | "pendingInputs"
  | "tools"
  | "interactions"
> & {
  turns: {
    turnId: string;
    threadId: string;
    placement?: import("./managed.js").ExecutionPlacement;
    input: string;
    subject: string;
    status: string;
    output?: string;
    reason?: string;
  }[];
  collaborative?: boolean;
};
export type ChatUpdate =
  | { type: "snapshot"; snapshot: ChatSnapshot }
  | { type: "preview"; preview: Data }
  | {
      type: "committed";
      event: {
        seq: string;
        cursor: string;
        type: string;
        turnId?: string;
        data: Data;
      };
    };

function project(view: ManagedSnapshot): ChatSnapshot {
  const role =
    view.role === "contributor"
      ? "editor"
      : (view.role ?? (view.collaborative ? "viewer" : "owner"));
  return {
    ...view,
    role,
    collaborative: view.collaborative === true,
    closed: view.lifecycle !== "active",
    threads: [{ threadId: "main", agentId: view.agentId }],
    turns: view.turns.map((t) => ({
      ...t,
      threadId: "main",
      subject: t.author?.username ?? "",
      reason: typeof t.error === "string" ? t.error : undefined,
    })),
    messages: view.notes.map((n) => ({
      role: "user",
      inputKind: "steer",
      messageId: n.id,
      turnId: n.turnId,
      threadId: "main",
      text: n.text ?? "",
      sequence: view.sequence,
      createdAt: view.createdAt,
    })),
  };
}

/** Both transports use explicit mode selection. Never retry a credential at another service. */
export class AgentClient {
  constructor(readonly transport: RuntimeClient | ManagedAgentClient) {}
  static async connect({
    mode,
    endpoint,
    token,
    tenant,
    namespace,
  }: Connection) {
    if (mode === "local")
      return new AgentClient(new RuntimeClient(endpoint, token));
    if (mode !== "cloud") throw Error("Select local or cloud");
    return new AgentClient(
      await ManagedAgentClient.connect(endpoint, token, { tenant, namespace }),
    );
  }
  get cloud() {
    return this.transport instanceof ManagedAgentClient
      ? this.transport
      : undefined;
  }
  open(id: string) {
    return new AgentSession(this.transport.open(id));
  }
  openReference(ref: SessionReference) {
    const session = this.open(ref.sessionId);
    if (canonical(session.reference(ref.threadId)) !== canonical(ref))
      throw Error("Open this session using its original service and workspace");
    return session;
  }
  async createSession(options: SessionOptions = {}) {
    if (this.transport instanceof ManagedAgentClient) {
      const agentId =
        options.agentId || (await this.transport.resolveAgentId());
      return new AgentSession(
        await this.transport.createSession({ ...options, agentId }),
      );
    }
    if (options.teamwork || options.deviceId)
      throw Error("Team and device binding require Cloud Agents");
    return new AgentSession(
      await this.transport.createSession({
        agentId: options.agentId || "default",
        title: options.title,
      }),
    );
  }
  async importSession(
    preview: TransferPreview,
    options: {
      confirmedDigest: string;
      requestId: string;
      agentId: string;
      title?: string;
    },
  ) {
    const actual = await sha256(canonical(preview.context));
    if (
      !options.requestId ||
      !options.agentId ||
      actual !== preview.digest ||
      actual !== options.confirmedDigest
    )
      throw Error("Confirm the exact preview digest and select a target Agent");
    if (!/^[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,76}$/.test(options.requestId))
      throw Error("Invalid transfer request ID");
    const requestId = "transfer-" + options.requestId;
    const title = options.title || "Imported conversation";
    const session =
      this.transport instanceof ManagedAgentClient
        ? await this.transport.createSession({
            agentId: options.agentId,
            title,
            requestId,
          })
        : await this.transport.createSession({
            agentId: options.agentId,
            title,
            sessionId: requestId,
            private: true,
          });
    const data = { context: preview.context, confirmedDigest: actual };
    if (session instanceof ManagedSession)
      await session.request("importContext", data, requestId);
    else await session.request("importContext", { ...data, requestId });
    return new AgentSession(session);
  }
  async list(after?: string): Promise<{
    items: { sessionId: string; title: string; createdAt: number }[];
    nextCursor?: string;
  }> {
    if (this.transport instanceof ManagedAgentClient)
      return this.transport.list(after);
    const { items, nextCursor } = await this.transport.list(after);
    return {
      items: items.map(({ sessionId, title, createdAt }) => ({
        sessionId,
        title,
        createdAt,
      })),
      nextCursor,
    };
  }
}
export class AgentSession {
  constructor(readonly transport: RuntimeSession | ManagedSession) {}
  get sessionId() {
    return this.transport.sessionId;
  }
  get cloud() {
    return this.transport instanceof ManagedSession
      ? this.transport
      : undefined;
  }
  reference(threadId?: string): SessionReference {
    this.checkThread(threadId);
    if (this.transport instanceof ManagedSession) {
      const { endpoint, space } = this.transport.client;
      return {
        mode: "cloud",
        endpoint: referenceEndpoint(endpoint),
        tenant: space.tenant,
        namespace: space.name,
        sessionId: this.sessionId,
        threadId,
      };
    }
    return {
      mode: "local",
      endpoint: referenceEndpoint(this.transport.transport.endpoint),
      sessionId: this.sessionId,
      threadId,
    };
  }
  async streamScope(subscriber: string, threadId?: string) {
    if (!subscriber.trim()) throw Error("Choose a distinct subscription ID");
    const authorization =
      this.transport instanceof ManagedSession
        ? (await this.transport.client.headers()).Authorization
        : (await this.transport.transport.headers()).authorization;
    return sha256(
      canonical([this.reference(threadId), subscriber, authorization]),
    );
  }
  // Persist only after the consumer has accepted a snapshot or committed event.
  async follow(
    subscriber: string,
    bookmarks: {
      load: (scope: string) => Promise<StreamBookmark | undefined>;
      save: (bookmark: StreamBookmark) => Promise<void>;
    },
    receive: (update: ChatUpdate) => Promise<void>,
    options: Omit<StreamOptions, "cursor" | "fromSnapshot"> = {},
  ) {
    const scope = await this.streamScope(subscriber, options.threadId);
    const saved = await bookmarks.load(scope);
    if (saved && (saved.scope !== scope || !/^\d+$/.test(saved.sequence)))
      throw Error("Invalid subscription bookmark");
    let sequence = saved ? BigInt(saved.sequence) : -1n;
    const stream = {
      ...options,
      fromSnapshot: !saved,
      cursor: saved?.cursor,
      sequence: saved?.sequence,
    };
    for await (const update of this.watch(stream)) {
      if (options.signal?.aborted) return;
      if (update.type === "preview") {
        await receive(update);
        continue;
      }
      const cursor =
        update.type === "snapshot"
          ? update.snapshot.cursor
          : update.event.cursor;
      const seq = BigInt(
        update.type === "snapshot"
          ? update.snapshot.sequence
          : update.event.seq,
      );
      if (update.type === "committed" && seq <= sequence) continue;
      await receive(update);
      await bookmarks.save({ scope, cursor, sequence: String(seq) });
      sequence = seq;
    }
  }
  exportContext(
    options: {
      limit?: number;
      turnIds?: string[];
      summary?: string;
      resources?: { name: string; text: string }[];
    } = {},
  ): Promise<TransferPreview> {
    return this.transport.request<TransferPreview>("exportContext", options);
  }
  placement(): Promise<PlacementView> {
    return this.transport instanceof RuntimeSession
      ? this.transport.request<import("@agentrt/runtime-sdk").PlacementView>(
          "placement",
        )
      : this.transport.placement();
  }
  configurePlacement(
    ...args: Parameters<ManagedSession["configurePlacement"]>
  ) {
    if (!this.cloud)
      throw Error("Connect to Cloud Agents to assign a personal device");
    return this.cloud.configurePlacement(...args);
  }
  private checkThread(threadId?: string) {
    if (this.cloud && threadId && threadId !== "main")
      throw Error("Cloud sessions select their own thread");
  }
  async snapshot(
    signal?: AbortSignal,
    includeMessages = true,
    windowSize?: number,
  ): Promise<ChatSnapshot> {
    if (this.transport instanceof ManagedSession)
      return project(await this.transport.snapshot(signal, windowSize));
    return this.transport.snapshot(
      undefined,
      signal,
      includeMessages,
      windowSize,
    );
  }
  async history(
    options: {
      cursor?: string;
      limit?: number;
      direction?: "forward" | "backward";
    } = {},
  ) {
    if (this.transport instanceof ManagedSession) {
      const result = await this.transport.history(
        options.cursor,
        options.limit,
        options.direction,
      );
      return { ...result, hasMore: !!result.cursor };
    }
    return this.transport.history(options);
  }
  submit(
    input: string,
    options: {
      requestId?: string;
      threadId?: string;
      expectedPlacementRevision?: number;
    } = {},
  ) {
    this.checkThread(options.threadId);
    return this.transport.submit(input, options);
  }
  async receipt(requestId: string, threadId?: string) {
    this.checkThread(threadId);
    if (this.transport instanceof RuntimeSession)
      return this.transport.receipt(requestId, threadId);
    const receipt = await this.transport.receipt(requestId);
    const turnId = receipt.result?.runId ?? receipt.runId;
    return turnId
      ? {
          found: true as const,
          result: { ...receipt.result, requestId, turnId: String(turnId) },
        }
      : { found: false as const };
  }
  steer(id: string, input: string, threadId?: string, requestId?: string) {
    this.checkThread(threadId);
    return this.transport instanceof RuntimeSession
      ? this.transport.control(id, "steer", { input, threadId, requestId })
      : this.transport.steer(id, input, requestId);
  }
  cancel(id: string, threadId?: string, requestId?: string) {
    this.checkThread(threadId);
    return this.transport instanceof RuntimeSession
      ? this.transport.control(id, "cancel", { threadId, requestId })
      : this.transport.cancel(id, requestId);
  }
  approve(
    id: string,
    interactionId: string,
    approved: boolean,
    threadId?: string,
    requestId?: string,
  ) {
    this.checkThread(threadId);
    return this.transport instanceof RuntimeSession
      ? this.transport.control(id, "approve", {
          interactionId,
          approved,
          threadId,
          requestId,
        })
      : this.transport.approve(id, interactionId, approved, requestId);
  }
  async members() {
    if (this.transport instanceof RuntimeSession)
      return this.transport.members();
    const { members } = await this.transport.members();
    return {
      items: members.map((m) => ({
        subject: m.username,
        role: m.role === "contributor" ? "editor" : m.role,
      })),
    };
  }
  async share(subject: string, role: Exclude<Role, "owner"> | "revoke") {
    if (this.transport instanceof RuntimeSession)
      return this.transport.share(subject, role);
    if (role !== "revoke")
      return this.transport.invite(
        subject,
        role === "editor" ? "contributor" : role,
      );
    const member = (await this.transport.members()).members.find(
      (m) => m.username === subject,
    );
    if (!member) throw Error("Unknown session member");
    return this.transport.revoke(member.user);
  }
  async *watch(options: StreamOptions = {}): AsyncGenerator<ChatUpdate> {
    this.checkThread(options.threadId);
    if (this.transport instanceof RuntimeSession) {
      yield* this.transport.watch(options);
      return;
    }
    for await (const update of this.transport.watch(options)) {
      if (update.type === "snapshot")
        yield { type: "snapshot", snapshot: project(update.snapshot) };
      else if (update.type === "preview") {
        const p = update.preview;
        yield {
          type: "preview",
          preview: {
            ...p,
            text: p.data?.text ?? "",
            turnId: p.turnId ?? p.runId,
          },
        };
      } else {
        const e = update.event;
        yield {
          type: "committed",
          event: {
            ...e,
            seq: e.sequence,
            turnId: e.turnId ?? e.runId,
            type: e.type
              .replace(/^run\./, "turn.")
              .replace(/^turn\.cancelled$/, "turn.canceled"),
          },
        };
      }
    }
  }
}
