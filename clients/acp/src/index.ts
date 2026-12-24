#!/usr/bin/env node
import { createInterface } from "node:readline";
import { stdin, stdout } from "node:process";
import {
  type AgentSession,
  type ChatSnapshot,
  type ManagedTask,
  type Data,
  Fault,
} from "@agentrt/agent-sdk";
import { resolve } from "node:path";
import { commands, command, revision } from "./commands.js";
import { connectProfile } from "@agentrt/agent-sdk/node";

const client = await connectProfile();
const agent = process.env.AGENTRT_AGENT ?? "default";
type Active = {
  session: AgentSession;
  turn?: string;
  stop: AbortController;
  pending: Set<string>;
  cancel: boolean;
  observing: boolean;
};
const loaded = new Map<string, AgentSession>();
const active = new Map<string, Active>();
const permissions = new Map<
  string,
  { task: Active; resolve: (data: Data) => void }
>();
const send = (fields: Data) =>
  stdout.write(JSON.stringify({ jsonrpc: "2.0", ...fields }) + "\n");
function update(session: AgentSession, change: Data) {
  send({
    method: "session/update",
    params: { sessionId: session.sessionId, update: change },
  });
}
const text = (value: string) => ({ type: "text", text: value });
const chunk = (session: AgentSession, type: string, value: string) =>
  update(session, { sessionUpdate: type, content: text(value) });
const toolStatus = (status: string) =>
  status === "succeeded"
    ? "completed"
    : ["failed", "canceled"].includes(status)
      ? "failed"
      : status === "running"
        ? "in_progress"
        : "pending";
function presentTool(call: Data) {
  const recovery = call.toolRecovery;
  const note =
    recovery?.state === "verification_required" || call.status === "unknown"
      ? "Outcome unconfirmed · verify before retrying"
      : recovery?.state === "checking"
        ? "Checking original job (" + recovery.failures + ")"
        : recovery?.state === "workspace_unavailable"
          ? "Waiting for workspace"
          : recovery?.state === "retrying"
            ? "Retry scheduled"
            : "";
  return {
    toolCallId: call.executionId,
    title: [call.name, call.deviceId && "Device " + call.deviceId, note]
      .filter(Boolean)
      .join(" · "),
    kind: "other",
    status: toolStatus(call.status),
    ...(recovery && { _meta: { toolRecovery: recovery } }),
  };
}
function checkInput(condition: unknown, message: string): asserts condition {
  if (!condition) throw Object.assign(Error(message), { rpc: -32602 });
}
async function permission(
  task: Active,
  interaction: Data,
  child?: ManagedTask,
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
        title:
          interaction.name +
          (interaction.deviceId
            ? " · Device " + interaction.deviceId + " · returns to cloud"
            : ""),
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
    if (child) {
      await task.session.cloud!.respondTask(
        child,
        interaction.interactionId,
        outcome.optionId === "allow",
      );
      return;
    }
    await task.session.approve(
      interaction.turnId,
      interaction.interactionId,
      outcome.optionId === "allow",
    );
  } catch (error) {
    if (!(error instanceof Fault && error.status === 409)) throw error;
  }
}
// Subagents have their own event stream. Keep the editor's prompt scoped to its root.
async function followChildren(task: Active, session: AgentSession) {
  const seen = new Map<string, string>();
  while (!task.stop.signal.aborted && !task.cancel) {
    try {
      const tree = await session.cloud!.taskTree(task.turn);
      if (task.stop.signal.aborted || task.cancel) return;
      for (const child of tree.tasks.filter((t) => t.parentId && !t.detached)) {
        const previous = seen.get(child.sessionId);
        if (previous !== child.status) {
          seen.set(child.sessionId, child.status);
          update(session, {
            sessionUpdate: previous ? "tool_call_update" : "tool_call",
            toolCallId: child.sessionId,
            title: "Subagent · " + child.worker,
            kind: "other",
            status:
              child.status === "SUCCEEDED"
                ? "completed"
                : ["FAILED", "CANCELLED"].includes(child.status)
                  ? "failed"
                  : "in_progress",
            _meta: { runId: child.runId, rootRunId: child.rootRunId },
          });
        }
        for (const item of child.pending) {
          if (
            item.canRespond === false ||
            item.kind !== "confirmation" ||
            task.pending.has(item.id)
          )
            continue;
          task.pending.add(item.id);
          void permission(
            task,
            {
              interactionId: item.id,
              executionId: child.sessionId,
              name: child.worker + " · " + item.call?.name,
              args: item.call?.arguments,
            },
            child,
          ).catch((e) => console.error("subagent approval failed", e.message));
        }
      }
    } catch (e) {
      if (e instanceof Fault && [401, 403, 404].includes(e.status)) return;
    }
    if (!task.stop.signal.aborted)
      await new Promise((resolve) => setTimeout(resolve, 1500));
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
function complete(session: AgentSession, t: ChatSnapshot["turns"][number]) {
  if (t.output) chunk(session, "agent_message_chunk", t.output);
  if (t.status === "failed" || t.status === "interrupted")
    throw Error("Turn failed: " + (t.reason ?? t.output ?? "unknown"));
  return {
    stopReason: t.status === "canceled" ? "cancelled" : "end_turn",
    _meta: { turnId: t.turnId },
  };
}
async function prompt(session: AgentSession, params: Data, follow?: string) {
  const sid = session.sessionId;

  checkInput(
    Array.isArray(params.prompt) &&
      params.prompt.every(
        (b: Data) => b.type === "text" && typeof b.text === "string",
      ),
    "only text prompts supported",
  );
  const input = params.prompt.map((b: Data) => b.text).join("\n");
  if (!follow && input.trim().startsWith("/")) {
    const result = await command(
      session,
      input,
      (id) => prompt(session, params, id),
      (value) => chunk(session, "agent_message_chunk", value),
    );
    if (result) return result;
  }
  checkInput(!active.has(sid), "a prompt is already active");
  const task: Active = {
    session,
    stop: new AbortController(),
    pending: new Set(),
    cancel: false,
    observing: !!follow,
  };
  active.set(sid, task);
  const seen = new Map<string, string>();
  let trackingChildren = false;
  try {
    task.turn =
      follow ??
      (
        await session.submit(input, {
          requestId: params._meta?.requestId,
          expectedPlacementRevision: revision(session),
        })
      ).turnId;
    checkInput(task.turn, "Missing turn identifier");
    if (task.cancel && !follow) await session.cancel(task.turn);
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
        if (
          session.cloud &&
          !trackingChildren &&
          call.name.startsWith("agent__")
        ) {
          trackingChildren = true;
          void followChildren(task, session);
        }
        const toolCallId = call.executionId;
        const previous = seen.get(toolCallId);
        const identity = JSON.stringify([call.status, call.toolRecovery]);
        if (previous === identity) continue;
        seen.set(toolCallId, identity);
        update(session, {
          sessionUpdate: previous ? "tool_call_update" : "tool_call",
          ...presentTool(call),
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
      if (
        ["succeeded", "failed", "canceled", "interrupted"].includes(turn.status)
      )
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
      agentInfo: {
        name: "agentrt-acp",
        title: "Agent Runtime",
        version: "0.1.0",
      },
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
  if (client.cloud) {
    if (method === "_managed/recent") return client.cloud.recent(params);
    if (method === "_managed/unifiedInbox")
      return client.cloud.unifiedInbox(params);
    if (method === "_managed/businessInbox")
      return client.cloud.businessInbox(params);
    if (method === "_managed/readBusinessNotice")
      return client.cloud.readBusinessNotice(params.id);
    if (method === "_managed/inbox")
      return client.cloud.inboxPage({
        after: params.after,
        limit: params.limit,
        q: params.q,
        filter: params.filter,
        read: params.read,
        notifications: params.notifications,
      });
  }
  if (method === "session/list") {
    const result = client.cloud
      ? await client.cloud.recent({ after: params.cursor })
      : await client.list(params.cursor);
    return {
      sessions: result.items.map((s) => ({
        sessionId: s.sessionId,
        cwd: resolve(process.env.AGENTRT_CWD ?? process.cwd()),
        title: s.title,
        updatedAt: new Date(
          ("updatedAt" in s && Number(s.updatedAt)) || s.createdAt,
        ).toISOString(),
      })),
      nextCursor: result.nextCursor,
    };
  }
  if (method === "session/new" || method === "session/load") {
    checkInput(
      !params.mcpServers?.length,
      "Use registered tools instead of client-provided MCP servers",
    );
    let selectedAgent = agent;
    if (client.cloud && method === "session/new" && !process.env.AGENTRT_AGENT) {
      selectedAgent = await client.cloud.resolveAgentId();
    }
    const session =
      method === "session/new"
        ? await client.createSession({
            agentId: selectedAgent,
            ...(params._meta?.collaborative === true
              ? { collaborative: true }
              : {}),
            ...(params._meta?.teamwork === true ? { teamwork: true } : {}),
            ...(process.env.AGENTRT_DEVICE
              ? { deviceId: process.env.AGENTRT_DEVICE }
              : {}),
            title: "IDE · " + new Date().toISOString(),
          })
        : client.open(params.sessionId);
    if (method === "session/load") {
      const snap = await session.snapshot();
      for (const t of snap.turns) {
        chunk(session, "user_message_chunk", t.input);
        for (const c of snap.tools.filter((c) => c.turnId === t.turnId))
          update(session, {
            sessionUpdate: "tool_call",
            ...presentTool(c),
          });
        if (t.output) chunk(session, "agent_message_chunk", t.output);
      }
    }
    loaded.set(session.sessionId, session);
    update(session, {
      sessionUpdate: "available_commands_update",
      availableCommands: commands,
    });
    return method === "session/new" ? { sessionId: session.sessionId } : {};
  }
  const session = loaded.get(params.sessionId);
  checkInput(session, "unknown session");
  if (session.cloud) {
    if (method === "_managed/reauthorizeTask")
      return session.cloud.reauthorizeTask(params.decision, params.requestId);
    if (method === "_managed/reconcileTask")
      return session.cloud.reconcileTask(params.decision, params.requestId);
    if (method === "_managed/retryTask")
      return session.cloud.retryTask(params.task, params.requestId);
    if (method === "_managed/deliveries")
      return session.cloud.deliveries(params.after);
    if (method === "_managed/retryDelivery")
      return session.cloud.retryDelivery(params.delivery, params.requestId);
    if (method === "_managed/teamAudit") return session.cloud.teamAudit();
    if (method === "_managed/jobs")
      return session.cloud.jobs(
        params.parentId,
        params.cursor,
        params.limit,
        params.jobId,
      );
    if (method === "_managed/controlJob")
      return session.cloud.controlJob(
        params.job,
        params.command,
        params.requestId,
      );
    if (method === "_managed/state") {
      const thread = (await session.cloud.snapshot()).threads.find(
        (t) => t.threadId === (params.threadId ?? "main"),
      );
      checkInput(!!thread?.observable, "No public state for thread");
      return thread.observable;
    }
    if (method === "_managed/run") return session.cloud.run(params.runId);
    if (method === "_managed/usage") return session.cloud.usage(params.runId);
    if (method === "_managed/history")
      return session.cloud.history(
        params.cursor,
        params.limit,
        params.direction,
      );
    if (method === "_managed/editQueued")
      return session.cloud.editQueued(
        params.runId,
        params.expectedInputRevision,
        params.input,
        params.requestId,
      );
    if (method === "_managed/withdrawQueued")
      return session.cloud.withdrawQueued(
        params.runId,
        params.expectedInputRevision,
        params.requestId,
      );
    if (method === "_managed/cancelBatch")
      return session.cloud.cancelBatch(
        params.runIds,
        params.requestId,
        params.threadId,
      );
    if (method === "_managed/taskTree")
      return session.cloud.taskTree(params.runId);
    if (method === "_managed/triggers") return session.cloud.triggers();
    if (method === "_managed/trigger")
      return session.cloud.createTrigger(params.spec, params.requestId);
    if (method === "_managed/fireTrigger")
      return session.cloud.fireTrigger(
        params.id,
        params.eventId,
        params.text,
        params.requestId,
      );
    if (method === "_managed/disableTrigger")
      return session.cloud.disableTrigger(params.id, params.requestId);
    if (method === "_managed/respondTask") {
      checkInput(typeof params.approved === "boolean", "approval required");
      return session.cloud.respondTask(
        params.task,
        params.interactionId,
        params.approved,
        params.requestId,
      );
    }
    if (method === "_managed/cancelTask")
      return session.cloud.cancelTask(params.task, params.requestId);
    if (method === "_managed/steerTask")
      return session.cloud.steerTask(
        params.task,
        params.input,
        params.requestId,
      );
  }
  if (method === "session/prompt") return prompt(session, params);
  if (method === "session/cancel") {
    const task = active.get(session.sessionId);
    if (task) {
      task.cancel = true;
      if (task.observing) task.stop.abort();
      else if (task.turn) await session.cancel(task.turn);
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
