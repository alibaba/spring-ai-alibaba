#!/usr/bin/env node
import { createInterface } from "node:readline";
import { stdin, stdout } from "node:process";
import {
  AgentClient,
  type Data,
  type Session,
  type TurnView,
  Fault,
} from "@saa/runtime-sdk";
import { resolve } from "node:path";
import { readFileSync } from "node:fs";

const client = new AgentClient(
        process.env.SAA_URL ?? "http://127.0.0.1:8100",
        () =>
          process.env.SAA_TOKEN ??
          readFileSync(process.env.SAA_TOKEN_FILE!, "utf8").trim(),
      );
const agent = process.env.SAA_AGENT ?? "default";
type Active = {
  session: Session;
  turn?: string;
  stop: AbortController;
  pending: Set<string>;
  cancel: boolean;
};
const loaded = new Map<string, Session>();
const active = new Map<string, Active>();
const permissions = new Map<
  string,
  { task: Active; resolve: (data: Data) => void }
>();
const send = (fields: Data) =>
  stdout.write(JSON.stringify({ jsonrpc: "2.0", ...fields }) + "\n");
function update(session: Session, change: Data) {
  send({
    method: "session/update",
    params: { sessionId: session.sessionId, update: change },
  });
}
const text = (value: string) => ({ type: "text", text: value });
const chunk = (session: Session, type: string, value: string) =>
  update(session, { sessionUpdate: type, content: text(value) });
const toolStatus = (status: string) =>
  status === "succeeded"
    ? "completed"
    : ["failed", "canceled"].includes(status)
      ? "failed"
      : status === "running"
        ? "in_progress"
        : "pending";
function checkInput(condition: unknown, message: string): asserts condition {
  if (!condition) throw Object.assign(Error(message), { rpc: -32602 });
}
async function permission(
  task: Active,
  interaction: Data,
) {
  const requestId = "permission-" + crypto.randomUUID();
  const response = new Promise<Data>((resolve) =>
    permissions.set(requestId, { task, resolve }),
  );
  send({
    id: requestId,
    method: "session/request_permission",
    params: {
      sessionId: task.session.sessionId,
      toolCall: {
        toolCallId: interaction.executionId,
        title: interaction.name,
        rawInput: interaction.args,
      },
      options: [
        { optionId: "allow", name: "Allow once", kind: "allow_once" },
        { optionId: "reject", name: "Reject", kind: "reject_once" },
      ],
    },
  });
  const { outcome } = await response;
  if (task.cancel || task.stop.signal.aborted || !outcome) return;
  try {
    await task.session.approve(
      interaction.turnId,
      interaction.interactionId,
      outcome.optionId === "allow",
      interaction.threadId,
    );
  } catch (error) {
    if (!(error instanceof Fault && error.status === 409)) throw error;
  }
}
function stop(task: Active) {
  task.stop.abort();
  for (const [key, p] of permissions)
    if (p.task === task) {
      p.resolve({});
      permissions.delete(key);
    }
  active.delete(task.session.sessionId);
}
function complete(session: Session, t: TurnView) {
  if (t.output) chunk(session, "agent_message_chunk", t.output);
  if (t.status === "failed")
    throw Error("Turn failed: " + (t.output ?? "unknown"));
  return {
    stopReason: t.status === "canceled" ? "cancelled" : "end_turn",
    _meta: { turnId: t.turnId },
  };
}
async function prompt(session: Session, params: Data) {
  const sid = session.sessionId;
  checkInput(!active.has(sid), "a prompt is already active");
  checkInput(
    Array.isArray(params.prompt) &&
      params.prompt.every(
        (b: Data) => b.type === "text" && typeof b.text === "string",
      ),
    "only text prompts supported",
  );
  const task: Active = {
    session,
    stop: new AbortController(),
    pending: new Set(),
    cancel: false,
  };
  active.set(sid, task);
  const seen = new Map<string, string>();
  try {
    const input = params.prompt.map((b: Data) => b.text).join("\n");
    task.turn = (
      await session.submit(input, { requestId: params._meta?.requestId })
    ).turnId;
    if (task.cancel) await session.cancel(task.turn);
    for await (const ev of session.watch({
      signal: task.stop.signal,
      fromSnapshot: true,
    })) {
      if (
        ev.type === "preview" ||
        (ev.type === "committed" &&
          (ev.event.turnId ??
            ("runId" in ev.event ? ev.event.runId : undefined)) !== task.turn)
      )
        continue;
      const state =
        ev.type === "snapshot" ? ev.snapshot : await session.snapshot();
      const turn = state.turns.find((t) => t.turnId === task.turn);
      if (!turn) continue;
      for (const call of state.tools.filter((c) => c.turnId === task.turn)) {
        const toolCallId = call.executionId;
        const previous = seen.get(toolCallId);
        if (previous === call.status) continue;
        seen.set(toolCallId, call.status);
        update(session, {
          sessionUpdate: previous ? "tool_call_update" : "tool_call",
          toolCallId,
          title: call.name,
          kind: "other",
          status: toolStatus(call.status),
        });
      }
      for (const item of state.interactions.filter(
        (c) =>
          c.turnId === task.turn && c.canRespond && c.status === "approval",
      )) {
        if (!task.cancel && !task.pending.has(item.interactionId)) {
          task.pending.add(item.interactionId);
          void permission(task, item).catch((e) =>
            console.error("approval failed", e.message),
          );
        }
      }
      if (["succeeded", "failed", "canceled"].includes(turn.status))
        return complete(session, turn);
    }
    return { stopReason: "cancelled" };
  } finally {
    stop(task);
  }
}
let initialized = false;
async function dispatch(method: string, params: Data) {
  if (method === "initialize") {
    initialized = true;
    return {
      protocolVersion: 1,
      agentInfo: { name: "saa", title: "Spring AI Alibaba", version: "0.1.0" },
      agentCapabilities: {
        loadSession: true,
        promptCapabilities: {
          image: false,
          audio: false,
          embeddedContext: false,
        },
        sessionCapabilities: { list: {} },
      },
      authMethods: [],
    };
  }
  checkInput(initialized, "initialize first");
  if(method==="session/list"){
    const result=await client.list(params.cursor);
    return {
      sessions: result.items.map((s) => ({
        sessionId: s.sessionId,
        cwd: resolve(process.env.SAA_CWD ?? process.cwd()),
        title: s.title,
        updatedAt:new Date(s.createdAt).toISOString(),
      })),
      nextCursor:result.items.length === 100?result.items.at(-1)?.sessionId:undefined,
    };
  }
  if (method === "session/new" || method === "session/load") {
    checkInput(
      !params.mcpServers?.length,
      "Use registered tools instead of client-provided MCP servers",
    );
    const session = method === "session/new" ? await client.createSession({agentId:agent, title:"IDE · "+new Date().toISOString()}) :client.open(params.sessionId);
    if(method==="session/load"){
      const snap = await session.snapshot("main");
      for (const t of snap.turns) {
        chunk(session, "user_message_chunk", t.input);
        for (const c of snap.tools.filter((c) => c.turnId === t.turnId))
          update(session, {
            sessionUpdate: "tool_call",
            toolCallId: c.executionId,
            title: c.name,
            kind: "other",
            status: toolStatus(c.status),
          });
        if (t.output) chunk(session, "agent_message_chunk", t.output);
      }
    }
    loaded.set(session.sessionId, session);
    return method === "session/new" ? { sessionId: session.sessionId } : {};
  }
  const session = loaded.get(params.sessionId);
  checkInput(session, "unknown session");
  if (method === "session/prompt") return prompt(session, params);
  if (method === "session/cancel") {
    const task = active.get(session.sessionId);
    if (task) {
      task.cancel = true;
      if (task.turn) await session.cancel(task.turn);
    }
    return {};
  }
  throw Object.assign(Error("method not found"), { rpc: -32601 });
}

const io = createInterface({ input: stdin, crlfDelay: Infinity });
io.on("line", (line) => {
  let req: Data;
  try {
    req = JSON.parse(line);
  } catch {
    send({ id: null, error: { code: -32700, message: "Parse error" } });
    return;
  }
  if (!req.method) {
    const pending = permissions.get(req.id);
    if (pending) {
      permissions.delete(req.id);
      pending.resolve(req.result ?? {});
    }
    return;
  }
  void dispatch(req.method, req.params ?? {})
    .then((result) => {
      if (req.id !== undefined) send({ id: req.id, result });
    })
    .catch((error) => {
      if (req.id !== undefined)
        send({
          id: req.id,
          error: {
            code: error.rpc ?? (error.status === 401 ? -32000 : -32603),
            message: error.message,
          },
        });
    });
});
io.once("close", () => {
  for (const task of active.values()) stop(task);
});
