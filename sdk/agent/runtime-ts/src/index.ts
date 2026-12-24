import {
  VERSION,
  Fault,
  id,
  parseStrict,
  followState,
  type ApiGroup,
  type Definition,
  type ToolCompletion,
  type ToolCompletionReceipt,
  type Data,
  type EventRecord,
  type HistoryPage,
  type CheckpointPage,
  type Receipt,
  type Snapshot,
  type Artifact,
  type TurnView,
  type Role,
} from "@agentrt/protocol";
export * from "@agentrt/protocol";
import { delay, type Token } from "./shared.js";
export { delay, type Token } from "./shared.js";
export interface StreamOptions {
  threadId?: string;
  cursor?: string;
  signal?: AbortSignal;
  preview?: boolean;
  fromSnapshot?: boolean;
  includeMessages?: boolean;
  windowSize?: number;
  reconnect?: boolean;
}
export type Update =
  | { type: "snapshot"; snapshot: Snapshot }
  | { type: "committed"; event: EventRecord }
  | { type: "preview"; preview: Data };

function fault(data: Data, status: number) {
  return new Fault(
    data.error?.code ?? "HTTP",
    data.error?.message ?? "HTTP " + status,
    status,
  );
}
export class Transport {
  readonly endpoint: string;
  constructor(
    endpoint: string,
    private token: Token,
  ) {
    this.endpoint = endpoint.replace(/\/$/, "");
  }
  async headers(): Promise<Record<string, string>> {
    return {
      authorization:
        "Bearer " +
        (typeof this.token === "string" ? this.token : await this.token()),
      "content-type": "application/json",
    };
  }
  async rpc<T = Data>(
    group: ApiGroup,
    op: string,
    data: Data = {},
    signal?: AbortSignal,
  ): Promise<T> {
    const res = await fetch(this.endpoint + "/v1/" + group + "/" + op, {
      method: "POST",
      headers: await this.headers(),
      body: JSON.stringify({ version: VERSION, data }),
      signal: AbortSignal.any([
        AbortSignal.timeout(45000),
        ...(signal ? [signal] : []),
      ]),
      redirect: "error",
    });
    const envelope = parseStrict(await res.text());
    if (!res.ok) throw fault(envelope, res.status);
    if (envelope.version !== VERSION || !envelope.data)
      throw new Fault("VERSION", "incompatible response");
    return envelope.data;
  }
  async *stream(
    sessionId: string,
    options: StreamOptions,
  ): AsyncGenerator<Update> {
    const params = new URLSearchParams({ sessionId });
    if (options.threadId) params.set("threadId", options.threadId);
    if (options.preview) params.set("preview", "true");
    const headers = await this.headers();
    if (options.cursor) headers["last-event-id"] = options.cursor;
    const res = await fetch(this.endpoint + "/v1/session/watch?" + params, {
      headers,
      signal: options.signal,
      redirect: "error",
    });
    if (!res.ok) throw fault(parseStrict(await res.text()), res.status);
    const reader = res.body!.pipeThrough(new TextDecoderStream()).getReader();
    let buffer = "";
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) return;
        buffer += value;
        buffer = buffer.replaceAll("\r\n", "\n");
        let pos: number;
        while ((pos = buffer.indexOf("\n\n")) >= 0) {
          const frame = buffer.slice(0, pos);
          buffer = buffer.slice(pos + 2);
          const lines = frame.split("\n");
          const kind = lines
            .find((line) => line.startsWith("event:"))
            ?.slice(6)
            .trim();
          const content = lines
            .filter((line) => line.startsWith("data:"))
            .map((line) => line.slice(5).trimStart())
            .join("\n");
          if (!content) continue;
          const data = parseStrict(content);
          if (kind === "error")
            throw fault(
              data,
              data.status ??
                (data.error?.code === "RESET_REQUIRED" ? 410 : 403),
            );
          if (kind === "committed") yield { type: "committed", event: data };
          if (kind === "preview") yield { type: "preview", preview: data };
        }
        if (buffer.length > 8 * 1024 * 1024)
          throw new Fault("LIMIT", "oversized frame");
      }
    } finally {
      await reader.cancel().catch(() => {});
    }
  }
}
export class AgentClient {
  readonly transport: Transport;
  constructor(endpoint: string, token: Token) {
    this.transport = new Transport(endpoint, token);
  }
  /** Supply a provider credential scoped to one execution target. */
  completeTool(completion: ToolCompletion, signal?: AbortSignal) {
    return this.transport.rpc<ToolCompletionReceipt>(
      "execution",
      "complete",
      completion,
      signal,
    );
  }
  forAgent<const D extends Pick<Definition, "id" | "version" | "handlers">>(
    spec: D,
  ) {
    const agentId = id(spec.id);
    const expectedAgentVersion = id(spec.version);
    const open = (sessionId: string) =>
      new Session<keyof D["handlers"] & string>(this.transport, id(sessionId), {
        agentId,
        expectedAgentVersion,
      });
    return {
      open,
      createSession: async (
        options: { sessionId?: string; title?: string; private?: boolean } = {},
      ) => {
        const sessionId = options.sessionId ?? crypto.randomUUID();
        await this.transport.rpc("session", "create", {
          ...options,
          sessionId,
          agentId,
          expectedAgentVersion,
        });
        return open(sessionId);
      },
    };
  }
  async createSession(
    options: {
      sessionId?: string;
      agentId?: string;
      title?: string;
      private?: boolean;
    } = {},
  ) {
    const sessionId = options.sessionId ?? crypto.randomUUID();
    await this.transport.rpc("session", "create", { ...options, sessionId });
    return this.open(sessionId);
  }
  list(after?: string) {
    return this.transport.rpc<{ items: Data[]; nextCursor?: string }>(
      "session",
      "list",
      { after },
    );
  }
  open(sessionId: string) {
    return new Session(this.transport, id(sessionId));
  }
}
export class Session<H extends string = string> {
  constructor(
    readonly transport: Transport,
    readonly sessionId: string,
    private readonly expected?: {
      agentId: string;
      expectedAgentVersion: string;
    },
  ) {}
  request<T = Data>(op: string, data: Data = {}, signal?: AbortSignal) {
    return this.transport.rpc<T>(
      "session",
      op,
      { ...data, sessionId: this.sessionId },
      signal,
    );
  }
  submit(
    input: string,
    options: {
      requestId?: string;
      threadId?: string;
      business?: Data;
      expiresAt?: number;
      maxModelCalls?: number;
      maxTokensPerTurn?: number;
      handler?: H;
      expectedPlacementRevision?: number;
    } = {},
  ) {
    return this.request<Receipt>("submit", {
      ...options,
      ...this.expected,
      input,
      requestId: options.requestId ?? crypto.randomUUID(),
    });
  }
  receipt(requestId: string, threadId?: string) {
    return this.request<{ found: false } | { found: true; result: Receipt }>(
      "receipt",
      { requestId, threadId },
    );
  }
  cancelBatch(
    turnIds: string[],
    threadId?: string,
    requestId: string = crypto.randomUUID(),
  ) {
    return this.request("cancelBatch", { requestId, turnIds, threadId });
  }
  jobs(
    options: {
      parentId?: string;
      jobId?: string;
      limit?: number;
      cursor?: string;
    } = {},
  ) {
    return this.request<{
      items: (TurnView & {
        parentId: string;
        jobId: string;
        mode: string;
        executionId: string;
        waitingOn: string[];
      })[];
      cursor?: string;
    }>("jobs", options);
  }
  runs(
    options: {
      threadId?: string;
      status?: string;
      limit?: number;
      cursor?: string;
    } = {},
  ) {
    return this.request<{
      items: TurnView[];
      hasMore: boolean;
      cursor?: string;
    }>("runs", options);
  }
  turn(turnId: string) {
    return this.request<TurnView & { tools: Data[] }>("turn", { turnId });
  }
  artifacts() {
    return this.request<{ items: Artifact[] }>("artifacts");
  }
  upload(
    name: string,
    base64: string,
    requestId: string = crypto.randomUUID(),
  ) {
    return this.request<Artifact>("upload", { name, base64, requestId });
  }
  download(artifactId: string) {
    return this.request<Artifact & { base64: string }>("download", {
      artifactId,
    });
  }
  handoff(from: string, to: string, workspace: string, manifest: string) {
    return this.request("handoff", {
      requestId: crypto.randomUUID(),
      from,
      to,
      workspace,
      manifest,
    });
  }
  members() {
    return this.request<{ items: { subject: string; role: Role }[] }>(
      "members",
    );
  }
  usage(filters: { turnId?: string; runId?: string; threadId?: string } = {}) {
    return this.request("usage", filters);
  }
  graph(turnId: string) {
    return this.request("graph", { turnId });
  }
  snapshot(
    threadId?: string,
    signal?: AbortSignal,
    includeMessages?: boolean,
    windowSize?: number,
  ) {
    return this.request<Snapshot>(
      "snapshot",
      { threadId, includeMessages, windowSize },
      signal,
    );
  }
  history(
    options: {
      direction?: "forward" | "backward";
      threadId?: string;
      cursor?: string;
      limit?: number;
    } = {},
  ) {
    return this.request<HistoryPage>("history", options);
  }
  consume(
    consumer: string,
    options: { threadId?: string; limit?: number } = {},
  ) {
    return this.request<{
      events: EventRecord[];
      previous: string;
      cursor: string;
      hasMore: boolean;
    }>("consume", { consumer, ...options });
  }
  ack(
    consumer: string,
    page: { previous?: string; cursor: string },
    options: { threadId?: string; reset?: boolean } = {},
  ) {
    return this.request("ack", {
      consumer,
      previous: page.previous,
      cursor: page.cursor,
      ...options,
    });
  }
  events(options: { threadId?: string; cursor?: string; limit?: number } = {}) {
    return this.request<{
      events: EventRecord[];
      cursor: string;
      hasMore: boolean;
      highWatermark: string;
    }>("events", options);
  }
  close(threadId?: string) {
    return this.request("close", { threadId });
  }
  checkpoints(
    options: { threadId?: string; after?: number; limit?: number } = {},
  ) {
    return this.request<CheckpointPage>("checkpoints", options);
  }
  restore(
    position: number,
    expectedPosition: number,
    options: { threadId?: string; requestId?: string } = {},
  ) {
    return this.request<{
      threadId: string;
      position: number;
      sourcePosition: number;
      requestId: string;
    }>("restore", {
      position,
      expectedPosition,
      threadId: options.threadId,
      requestId: options.requestId ?? crypto.randomUUID(),
    });
  }
  thread(threadId: string, sourceThreadId?: string, position?: number) {
    return this.request(sourceThreadId ? "fork" : "openThread", {
      threadId,
      sourceThreadId,
      position,
      requestId: crypto.randomUUID(),
    });
  }
  share(subject: string, role: Exclude<Role, "owner"> | "revoke") {
    return this.request("share", {
      subject,
      role,
      requestId: crypto.randomUUID(),
    });
  }
  control(turnId: string, action: string, params: Data = {}) {
    return this.request<Receipt>("control", {
      ...params,
      turnId,
      action,
      requestId: params.requestId ?? crypto.randomUUID(),
    });
  }
  steer(turnId: string, input: string, threadId?: string) {
    return this.control(turnId, "steer", { input, threadId });
  }
  cancel(turnId: string, threadId?: string) {
    return this.control(turnId, "cancel", { threadId });
  }
  approve(
    turnId: string,
    interactionId: string,
    approved: boolean,
    threadId?: string,
  ) {
    return this.control(turnId, "approve", {
      interactionId,
      approved,
      threadId,
    });
  }
  respond(
    turnId: string,
    interactionId: string,
    result: unknown,
    threadId?: string,
  ) {
    return this.control(turnId, "respond", { interactionId, result, threadId });
  }

  watchState(
    threadId = "main",
    options: Pick<StreamOptions, "signal" | "reconnect"> = {},
  ) {
    return followState(threadId, () =>
      this.watch({ ...options, threadId, fromSnapshot: true }),
    );
  }

  // The generator advances only when the caller asks for its next item.
  async *watch(opts: StreamOptions = {}): AsyncGenerator<Update> {
    let { cursor, fromSnapshot, signal } = opts;
    let retries = 0;
    while (!signal?.aborted) {
      try {
        if (fromSnapshot) {
          const snapshot = await this.snapshot(
            opts.threadId,
            signal,
            opts.includeMessages,
            opts.windowSize,
          );
          yield { type: "snapshot", snapshot };
          fromSnapshot = false;
          cursor = snapshot.cursor;
        }
        for await (const update of this.transport.stream(this.sessionId, {
          ...opts,
          cursor,
        })) {
          retries = 0;
          yield update;
          if (update.type === "committed") cursor = update.event.cursor;
        }
        if (opts.reconnect === false) return;
      } catch (error) {
        if (signal?.aborted) return;
        if (error instanceof Fault && error.code === "RESET_REQUIRED") {
          fromSnapshot = true;
          continue;
        }
        if (
          opts.reconnect === false ||
          (error instanceof Fault && error.status < 500 && error.status !== 429)
        )
          throw error;
      }
      await delay(
        Math.min(10000, 200 * 2 ** Math.min(retries++, 6)) *
          (0.75 + Math.random() * 0.25),
        signal,
      ).catch(() => {});
    }
  }
}
