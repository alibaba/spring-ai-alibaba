import {
  AgentClient as RuntimeClient,
  Session as RuntimeSession,
  type Role,
  type Snapshot,
  type StreamOptions,
  type Data,
} from "@saa/runtime-sdk";
import {
  ManagedAgentClient,
  ManagedSession,
  type ManagedSnapshot,
} from "./managed.js";
import type { Token } from "./shared.js";

export type Mode = "local" | "cloud";
export interface Connection {
  mode: Mode;
  endpoint: string;
  token: Token;
  tenant?: string;
  namespace?: string;
}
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
  | "cursor"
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
  async list(
    after?: string,
  ): Promise<{
    items: { sessionId: string; title: string; createdAt: number }[];
    nextCursor?: string;
  }> {
    if (this.transport instanceof ManagedAgentClient)
      return this.transport.list(after);
    const { items } = await this.transport.list(after);
    return {
      items: items.map(({ sessionId, title, createdAt }) => ({
        sessionId,
        title,
        createdAt,
      })),
      nextCursor: items.length === 100 ? items.at(-1)?.sessionId : undefined,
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
  private checkThread(threadId?: string) {
    if (this.cloud && threadId && threadId !== "main")
      throw Error("Cloud sessions select their own thread");
  }
  async snapshot(
    signal?: AbortSignal,
    includeMessages = true,
  ): Promise<ChatSnapshot> {
    if (this.transport instanceof ManagedSession)
      return project(await this.transport.snapshot(signal));
    return this.transport.snapshot(undefined, signal, includeMessages);
  }
  submit(
    input: string,
    options: { requestId?: string; threadId?: string } = {},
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
