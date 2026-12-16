import { authHeaders, readApiError } from './http';
import { managedRequest, managedSessionCreateBody, normalizeManagedSession, type ManagedSession, type ManagedSessionWire, type CreateManagedSessionRequest } from './managedSessions';

/** Agent API v1: opaque cursors belong to one session; committed deltas replay with their records. */
export interface AgentSessionEvent {
  schema_version?: number;
  id?: string;
  type: string;
  session_id: string;
  created_at?: number | string;
  cursor?: string;
  ephemeral?: boolean;
  data: Record<string, unknown>;
}
export interface AgentTurn {
  id: string;
  sessionId: string;
  status: string;
  createdAt: number;
  updatedAt?: number;
  admissionSequence?: number;
  deliveryStatus?: string;
  deliveryError?: string;
  errorCode?: string;
  error?: { code: string; message?: string };
}
export interface AgentSessionSnapshot {
  sequence?: string;
  session: ManagedSession;
  as_of: string;
  items: AgentSessionEvent[];
  turns: AgentSessionEvent[];
  runs: AgentSessionEvent[];
  steps?: AgentSessionEvent[];
  required_actions: AgentSessionEvent[];
  tools?: AgentSessionEvent[];
  inputs?: AgentSessionEvent[];
  action_commands?: AgentSessionEvent[];
  artifacts?: AgentSessionEvent[];
  subagents?: AgentSessionEvent[];
  usage?: Record<string, unknown>;
  resource_pages?: Record<string, AgentResourcePage>;
}
export interface AgentResourcePage {
  snapshot_id: string;
  as_of: string;
  expires_at: number;
  data: AgentSessionEvent[];
  next_cursor: string | null;
  has_more: boolean;
}
export interface ActionAnswer {
  request_id: string;
  allow?: boolean;
  reason?: string;
  output?: string;
  is_error?: boolean;
  value?: unknown;
}
const base = '/v1/sessions';
const path = (session: string) => `${base}/${encodeURIComponent(session)}`;
export class AgentRequestError extends Error {
  constructor(message: string, readonly status: number) { super(message); }
}
async function request<T>(url: string, init: RequestInit = {}): Promise<T> {
  const res = await fetch(url, { ...init, headers: { ...authHeaders(), 'Content-Type': 'application/json', ...init.headers } });
  if (!res.ok) throw new AgentRequestError((await readApiError(res, 'Agent API request failed')).message, res.status);
  return res.status === 204 ? undefined as T : res.json() as Promise<T>;
}
export const createAgentSession = async (input: CreateManagedSessionRequest) =>
  normalizeManagedSession(await request<ManagedSessionWire>(base, { method: 'POST', headers: { 'Idempotency-Key': crypto.randomUUID() }, body: JSON.stringify(managedSessionCreateBody(input)) }));
export interface DurableEvent {
  schemaVersion: '1'; eventId: string; session: { namespace: string; sessionId: string };
  runId: string | null; turnId?: string; sequence: string; cursor: string; type: string; data: Record<string, unknown>;
}
export interface FinalOutputMessage { id: string; content: Record<string, unknown>[] }
interface DurableRun {
  runId: string; status: string; revision: number; cancellationRequested: boolean;
  output?: unknown; error?: string; waiting?: { key: string };
}
interface DurableSnapshot {
  session: { sessionId: string }; runs: DurableRun[]; cursor: string; sequence: string;
  projection: Record<string, Record<string, Record<string, unknown>>>;
}
const obj = (value: unknown): Record<string, unknown> => value && typeof value === 'object' && !Array.isArray(value) ? value as Record<string, unknown> : {};
const status = (value: string) => ({ SUCCEEDED: 'completed', FAILED: 'failed', CANCELLED: 'cancelled', WAITING: 'requires_action' }[value] ?? value.toLowerCase());
/** Translate the universal protocol once, at the product presentation boundary. */
export function decodeSessionEvent(session: string, event: DurableEvent): AgentSessionEvent {
  if (event.schemaVersion !== '1' || event.session?.sessionId !== session || !event.eventId || !event.cursor || typeof event.sequence !== 'string' ||
      !/^[1-9][0-9]*$/.test(event.sequence) || /[\r\n]/.test(event.cursor) || !event.data)
    throw new AgentStreamError('Unsupported event schema or session scope', 400);
  const turnId = event.turnId ?? event.runId;
  const data: Record<string, unknown> = { ...event.data, turn_id: turnId, run_id: event.runId };
  let type = event.type;
  if (type === 'message.delta' || type === 'message.completed') {
    data.item_id = data.messageId;
    if (type === 'message.delta') { type = 'item.delta'; data.content = [{ type: 'text', text: data.text }]; }
    else {
      type = 'item.completed';
      data.item = data.message ?? { id: data.messageId, role: 'assistant', content: [{ type: 'text', text: data.text }], status: 'completed' };
    }
  } else if (type === 'approval.requested' || type === 'approval.resolved') {
    type = type === 'approval.requested' ? 'required_action.created' : 'required_action.resolved';
    data.request_id = data.interactionId;
    data.tool_call = { name: data.name, id: data.executionId ?? data.callId };
  } else if (type === 'message.edit' || (type === 'control.applied' && ['steer', 'inject'].includes(String(data.action)) && typeof data.input === 'string')) {
    type = 'item.completed';
    data.item_id = data.messageId ?? 'message:' + event.sequence;
    data.item = { id: data.item_id, role: 'user', content: [{type: 'text', text: data.input}], status: 'completed' };
  } else if (type === 'message.withdraw') {
    type = 'item.withdrawn'; data.item_id = data.messageId;
  } else if (type.startsWith('run.')) {
    if (type === 'run.accepted' && data.messageId && typeof data.input === 'string') {
      data.item = { id: data.messageId, role: 'user', content: [{type: 'text', text: data.input}], status: 'completed' };
    }
    if (type === 'run.succeeded' && typeof data.output === 'string') {
      data.item = { id: 'message:' + event.sequence, role: 'assistant', content: [{type: 'text', text: data.output}], status: 'completed' };
    }
    const outcome = type === 'run.state' && typeof data.status === 'string' ? data.status : type.slice(4);
    type = 'turn.' + ({ succeeded: 'completed', canceled: 'cancelled', queued: 'accepted', waiting: 'requires_action' }[outcome] ?? outcome);
    data.status = type.slice(5);
  } else if (type.startsWith('interaction.') && data.kind === 'confirmation' && !data.automatic) {
    type = type === 'interaction.requested' ? 'required_action.created' : 'required_action.resolved';
    data.request_id = data.id; data.tool_call = data.call;
  } else if (type.startsWith('tool.')) {
    const call = obj(data.call), result = obj(data.result);
    // Runtime assigns a stable execution ID. Model call IDs can repeat across steps.
    const runtimeTool = data.executionId && data.callId && !call.callId;
    data.task_id = data.executionId;
    data.tool_call_id = runtimeTool ? data.executionId : data.callId ?? call.callId;
    if (call.name) { data.name = call.name; data.input = call.arguments; }
    if (['tool.succeeded', 'tool.failed', 'tool.canceled'].includes(type)) {
      data.status = type === 'tool.succeeded' ? 'completed' : type === 'tool.canceled' ? 'cancelled' : 'failed'; type = 'tool.completed';
    }
    if (type === 'tool.result.accepted') { type = 'tool.completed'; data.output = Array.isArray(obj(result.result).content) ? obj(result.result).content : [{ type: 'text', text: typeof result.result === 'string' ? result.result : JSON.stringify(result.result ?? result.error) }]; data.status = result.state === 'SUCCEEDED' ? 'completed' : String(result.state ?? 'unknown').toLowerCase(); }
    if (type === 'tool.output') {
      type = 'tool.delta';
      data.output = typeof data.chunk === 'string' ? [{ type: 'text', text: data.chunk }] : obj(data.output).content ?? data.output;
    }
    if (type === 'tool.output.gap') type = 'tool.output_gap';
  }
  return { schema_version: 1, id: event.eventId, session_id: session, cursor: event.cursor, type, data };
}
export const getAgentSessionSnapshot = async (session: string, signal?: AbortSignal): Promise<AgentSessionSnapshot> => {
  const wire = await request<ManagedSessionWire & { snapshot: DurableSnapshot }>(path(session), { signal });
  const snapshot: AgentSessionSnapshot = { session: normalizeManagedSession(wire), as_of: wire.snapshot.cursor, sequence: wire.snapshot.sequence,
    items: [], turns: [], runs: [], tools: [], inputs: [], required_actions: [], usage: {} };
  const event = (type: string, data: Record<string, unknown>): AgentSessionEvent => ({ session_id: session, type, data });
  // Snapshot entries retain both the logical Turn and the current execution attempt.
  // Managed commands address the logical Turn, including after another Worker resumes it.
  const projection = wire.snapshot.projection;
  for (const message of Object.values(projection.messages ?? {}).sort((a, b) => BigInt(String(a.sequence ?? "0")) < BigInt(String(b.sequence ?? "0")) ? -1 : 1)) snapshot.items.push(event('item.completed', {
    item_id: message.messageId, turn_id: message.turnId ?? message.runId, item: message.message ?? { id: message.messageId, role: 'assistant',
      content: [{ type: 'text', text: message.text }], status: message.complete ? 'completed' : 'in_progress' },
  }));
  for (const run of wire.snapshot.runs) snapshot.turns.push(event('turn.' + status(run.status), { turn_id: run.runId, status: status(run.status) }));
  for (const interaction of Object.values(projection.interactions ?? {})) if (interaction.status === 'pending' && interaction.kind === 'confirmation' && !interaction.automatic)
    snapshot.required_actions.push(event('required_action.created', { ...interaction, turn_id: interaction.turnId ?? interaction.runId, request_id: interaction.id, tool_call: interaction.call }));
  for (const value of Object.values(projection.tools ?? {})) {
    const data = obj(value.data);
    snapshot.tools!.push(decodeSessionEvent(session, { schemaVersion: '1', eventId: String(value.eventId), session: { namespace: '', sessionId: session },
      runId: String(value.turnId ?? value.runId ?? data.runId ?? ''), sequence: String(value.sequence ?? '1'), cursor: wire.snapshot.cursor, type: String(value.type), data }));
  }
  const artifacts: DurableFile[] = [];
  let after: string | null = null;
  const pages = new Set<string>();
  do {
    const page: { data: DurableFile[]; nextCursor: string | null } = await managedRequest(session, 'artifacts', { after, limit: 100 }, 'read', signal);
    artifacts.push(...page.data);
    after = page.nextCursor;
    if (after && pages.has(after)) throw new Error('Artifact page did not advance');
    if (after) pages.add(after);
  } while (after);
  snapshot.artifacts = artifacts.map(value => event('artifact.published', { artifact_id: value.id, file_id: value.fileId,
    name: value.name, media_type: value.mediaType, size: value.size, sha256: value.sha256 }));
  return snapshot;
};
export const listAgentSessionEvents = async (session: string, after?: string, limit = 100) => {
  const page = await request<{ events: DurableEvent[]; cursor: string; highWatermark: string }>(
    `${path(session)}/events?${new URLSearchParams({ ...(after ? { cursor: after } : {}), limit: String(limit) })}`);
  return { data: page.events.map(event => decodeSessionEvent(session, event)), next_cursor: page.cursor,
    has_more: page.events.length > 0 && page.events[page.events.length - 1].sequence !== page.highWatermark };
};
function normalizeTurn(session: string, run: DurableRun): AgentTurn {
  return { id: run.runId, sessionId: session, status: status(run.status), createdAt: 0, updatedAt: run.revision,
    ...(run.error ? { error: { code: 'RUN_FAILED', message: run.error } } : {}) };
}
export const listAgentTurns = async (session: string) => (await listAgentTurnPage(session)).data;
export interface AgentTurnPage { data: AgentTurn[]; has_more: boolean; next_cursor: string | null }
export const listAgentTurnPage = async (session: string, after?: string, filter?: string, signal?: AbortSignal): Promise<AgentTurnPage> => {
  const page = await managedRequest<{ items: DurableRun[]; cursor: string | null }>(session, 'runs', { cursor: after ?? null, limit: 200 }, 'read', signal);
  const data = page.items.map(run => normalizeTurn(session, run)).filter(run => !filter || run.status === filter);
  return { data, has_more: page.cursor != null, next_cursor: page.cursor ?? null };
};
export const getAgentTurn = async (session: string, turn: string, signal?: AbortSignal) =>
  normalizeTurn(session, await managedRequest<DurableRun>(session, 'run', { runId: turn }, 'read', signal));
export interface AgentTurnCapabilities {
  runtime_kind: string;
  configuration_revision: string;
  available_commands: string[];
  supported_commands: Record<string, boolean>;
  checkpoint_restore: boolean;
  action_scope: string;
  files: boolean;
  file_input: boolean;
  artifacts: boolean;
}
export interface AgentSessionCapabilities {
  session_id: string; runtime_kind: string; configuration_revision: string;
  capabilities: { commands?: string[]; files: boolean; file_input: boolean; artifacts: boolean; budget?: boolean;
    checkpoints?: boolean; checkpoint_restore?: boolean; fork?: boolean };
}
export const getAgentSessionCapabilities = async (session: string, signal?: AbortSignal): Promise<AgentSessionCapabilities> => {
  const value = await managedRequest<{ commands?: string[]; files: boolean; artifacts: boolean; checkpoints: boolean; restore: boolean; fork: boolean }>(session, 'capabilities', {}, 'read', signal);
  return { session_id: session, runtime_kind: 'managed', configuration_revision: '', capabilities: {
    commands: value.commands, files: value.files, file_input: false, artifacts: value.artifacts, checkpoints: value.checkpoints, checkpoint_restore: value.restore, fork: value.fork, budget: true } };
};
export const getAgentTurnCapabilities = async (session: string, turn: string, signal?: AbortSignal): Promise<AgentTurnCapabilities> => {
  const run = await managedRequest<DurableRun>(session, 'run', { runId: turn }, 'read', signal);
  const active = !['SUCCEEDED', 'FAILED', 'CANCELLED'].includes(run.status);
  const commands = active ? ['cancel', 'steer', 'inject', ...(run.waiting?.key.startsWith('interaction:') ? ['actions'] : [])] : [];
  return { runtime_kind: 'managed', configuration_revision: '', available_commands: commands,
    supported_commands: Object.fromEntries(commands.map(name => [name, true])), checkpoint_restore: false,
    action_scope: turn, files: false, file_input: false, artifacts: false };
};
/** An older registry page must not replace a status already refreshed from a live event. */
export function mergeAgentTurns(previous: AgentTurn[], incoming: AgentTurn[], fresh = false): AgentTurn[] {
  const merged = new Map(previous.map(turn => [turn.id, turn]));
  for (const turn of incoming) {
    const old = merged.get(turn.id);
    if (!old || (turn.updatedAt ?? turn.createdAt) > (old.updatedAt ?? old.createdAt)
        || fresh && (turn.updatedAt ?? turn.createdAt) === (old.updatedAt ?? old.createdAt)) merged.set(turn.id, turn);
  }
  if (merged.size > 2000) throw new Error('Turn display limit reached. Refresh to view the latest turns.');
  return [...merged.values()].sort((a, b) => (b.admissionSequence ?? b.createdAt) - (a.admissionSequence ?? a.createdAt));
}

export type AgentInput = { message: string } | { input: Array<{ role: 'user'; content: Record<string, unknown>[] }> };
function inputContent(input: string | AgentInput): Record<string, unknown>[] {
  if (typeof input === 'string') return [{ type: 'text', text: input }];
  if ('message' in input) return [{ type: 'text', text: input.message }];
  if (input.input.length !== 1) throw new Error('A single user message is required');
  return input.input[0].content;
}
export const submitAgentTurn = async (session: string, message: string | AgentInput, idempotencyKey: string): Promise<AgentTurn> => {
  const receipt = await managedRequest<{ runId: string }>(session, 'submit', { input: { schemaVersion: '1', content: inputContent(message) } }, idempotencyKey);
  return getAgentTurn(session, receipt.runId);
};
export const cancelAgentTurn = (session: string, turn: string, key: string = crypto.randomUUID()) =>
  managedRequest(session, 'cancel', { runId: turn }, key);
export const answerAgentActions = async (session: string, turn: string, answers: ActionAnswer[], key: string) => {
  for (const answer of answers) {
    if (typeof answer.allow !== 'boolean') throw new Error('Only confirmation decisions are accepted');
    const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(JSON.stringify([key, answer.request_id])));
    const inputKey = [...new Uint8Array(digest)].map(byte => byte.toString(16).padStart(2, '0')).join('');
    await managedRequest(session, 'respond', { runId: turn, interactionId: answer.request_id, response: answer.allow }, inputKey);
  }
};
export const answerAgentSignal = (session: string, turn: string, requestId: string, valueJson: string, key: string) =>
  managedRequest(session, 'signal', { runId: turn, key: requestId, value: JSON.parse(valueJson) }, key);
export const steerAgentTurn = (session: string, turn: string, input: AgentInput, key: string) =>
  managedRequest(session, 'steer', { runId: turn, input: { schemaVersion: '1', content: inputContent(input) } }, key);
export const injectAgentContext = (session: string, turn: string, input: AgentInput, key: string) =>
  managedRequest(session, 'inject', { runId: turn, input: { schemaVersion: '1', content: inputContent(input) } }, key);
export interface AgentFile { file_id: string; name: string; media_type: string; size: number; sha256: string; download_url: string }
interface DurableFile { id: string; name: string; mediaType: string; size: number; sha256: string; fileId?: string; base64?: string }
const fileView = (value: DurableFile): AgentFile => ({ file_id: value.id, name: value.name, media_type: value.mediaType, size: value.size, sha256: value.sha256, download_url: '' });
export const uploadAgentFile = async (session: string, file: File, key: string): Promise<AgentFile> => {
  if (file.size > 8 * 1024 * 1024) throw new Error('File exceeds 8 MiB');
  const bytes = new Uint8Array(await file.arrayBuffer());
  let binary = ''; for (let start = 0; start < bytes.length; start += 8192) binary += String.fromCharCode(...bytes.subarray(start, start + 8192));
  return fileView(await managedRequest(session, 'file.put', { name: file.name, mediaType: file.type || 'application/octet-stream', base64: btoa(binary) }, key));
};
export async function downloadAgentFile(session: string, fileId: string): Promise<Blob> {
  const value = await managedRequest<DurableFile>(session, 'file.content', { id: fileId });
  if (value.size > 8 * 1024 * 1024 || typeof value.base64 !== 'string') throw new Error('Invalid file content');
  const binary = atob(value.base64), bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  if (bytes.length !== value.size) throw new Error('File size differs');
  return new Blob([bytes], { type: value.mediaType });
}
export interface AgentArtifact {
  artifact_id: string; name: string; media_type: string; sha256?: string;
  file_id?: string; uri?: string; download_url?: string; size?: number;
}
export const publishAgentArtifact = async (session: string, fileId: string, key: string): Promise<AgentArtifact> => {
  const value = await managedRequest<DurableFile>(session, 'artifact.publish', { fileId }, key);
  return { artifact_id: value.id, file_id: value.fileId, name: value.name, media_type: value.mediaType, size: value.size, sha256: value.sha256 };
};
export const deleteAgentArtifact = async (session: string, id: string): Promise<void> => { await managedRequest(session, 'artifact.delete', { id }); };
export async function downloadAgentArtifact(session: string, id: string): Promise<Blob> {
  const value = await managedRequest<DurableFile>(session, 'artifact.get', { id });
  if (!value.fileId) throw new Error('Artifact does not contain a file');
  return downloadAgentFile(session, value.fileId);
}
export type AgentSubagentSnapshot = Omit<AgentSessionSnapshot, 'session'> & { session: { id: string; parent_session_id: string } };
export const getAgentSubagentSnapshot = async (session: string, child: string, signal?: AbortSignal): Promise<AgentSubagentSnapshot> => {
  const value = await getAgentSessionSnapshot(child, signal);
  return { ...value, session: { id: child, parent_session_id: session } };
};
export interface AgentCheckpoint { position: string; headPosition: string; createdAt: number; turnId?: string }
export const listAgentCheckpoints = (session: string, after = '0', signal?: AbortSignal) =>
  managedRequest<AgentCheckpoint[]>(session, 'checkpoints', { after: Number(after), limit: 100 }, 'read', signal);
export const restoreAgentCheckpoint = (session: string, position: string, expectedPosition: string, key: string) =>
  managedRequest(session, 'restore', { position: Number(position), expectedPosition: Number(expectedPosition) }, key);
export const forkAgentSession = (session: string, position: string, key: string) =>
  managedRequest<ManagedSessionWire>(session, 'fork', { position: Number(position) }, key);
export interface AgentBudget { revision: number; maxModelCalls: number }
export const getAgentBudget = (session: string, signal?: AbortSignal) => managedRequest<AgentBudget>(session, 'budget', {}, 'read', signal);
export const setAgentBudget = (session: string, maxModelCalls: number, expectedRevision: number) =>
  managedRequest<AgentBudget>(session, 'budget.set', { maxModelCalls, expectedRevision });

export class AgentStreamError extends Error {
  constructor(message: string, readonly status: number) { super(message); }
}
function pause(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise(resolve => {
    const finish = () => { clearTimeout(timer); signal.removeEventListener('abort', finish); resolve(); };
    const timer = setTimeout(finish, ms);
    signal.addEventListener('abort', finish, { once: true });
    if (signal.aborted) finish();
  });
}

/** Reconnect after transport loss. EOF is never a completed turn; abort only closes this reader. */
function decodePreview(session: string, type: string, wire: unknown): AgentSessionEvent | undefined {
  if (!['message.started', 'message.delta', 'thinking.delta'].includes(type)) return;
  const envelope = obj(wire), payload = obj(envelope.data);
  if (typeof envelope.threadId !== 'string' || typeof envelope.turnId !== 'string' ||
      typeof payload.messageId !== 'string' || !Number.isSafeInteger(payload.attempt) ||
      !Number.isSafeInteger(payload.revision) ||
      (type !== 'message.started' && typeof payload.text !== 'string')) {
    throw new AgentStreamError('Invalid live preview', 400);
  }
  return {
    session_id: session, ephemeral: true, type: type === 'message.started' ? 'item.started' : 'item.delta',
    data: { ...payload, item_id: payload.messageId, turn_id: envelope.turnId,
      thread_id: envelope.threadId, run_id: envelope.runId,
      content: type === 'message.started' ? [] :
        [{ type: type === 'thinking.delta' ? 'thinking' : 'text', text: payload.text, block_id: payload.blockId }] },
  };
}

export async function streamAgentSession(session: string, options: {
  signal: AbortSignal;
  after?: string;
  preview?: boolean;
  onEvent: (event: AgentSessionEvent) => void | Promise<void>;
  onReady?: () => Promise<{ cursor: string; sequence: string } | void>;
  onUnavailable?: () => Promise<void>;
  onConnection?: (state: 'connected' | 'reconnecting') => void;
}): Promise<void> {
  let cursor = options.after ?? '';
  let sequence: bigint | undefined;
  let delay = 500;
  while (!options.signal.aborted) {
    let reader: ReadableStreamDefaultReader<Uint8Array> | undefined;
    try {
      const restored = await options.onReady?.();
      if (restored) {
        if (!/^(0|[1-9][0-9]*)$/.test(restored.sequence) || /[\r\n]/.test(restored.cursor)) throw new AgentStreamError('Invalid snapshot cursor', 400);
        cursor = restored.cursor; sequence = BigInt(restored.sequence);
      }
      const res = await fetch(`${path(session)}/events/stream${options.preview === false ? '' : '?deltas=MESSAGE,THINKING'}`, {
        headers: { ...authHeaders(), Accept: 'text/event-stream', ...(cursor ? { 'Last-Event-ID': cursor } : {}) }, signal: options.signal,
      });
      if (!res.ok) throw new AgentStreamError((await readApiError(res, 'Event stream failed')).message, res.status);
      if (!res.body) throw new Error('Event stream has no body');
      options.onConnection?.('connected');
      reader = res.body.getReader();
      const decoder = new TextDecoder();
      let buffer = '', data: string[] = [], eventType = '';
      const emit = async () => {
        if (data.length) {
          if (eventType === 'resync') throw new AgentStreamError('Event cursor expired; reload the snapshot', 410);
          const wire = JSON.parse(data.join('\n')) as DurableEvent;
          const preview = !wire.cursor && !wire.sequence ? decodePreview(session, eventType, wire) : undefined;
          if (preview) {
            await options.onEvent(preview);
            data = []; eventType = '';
            return;
          }
          const event = decodeSessionEvent(session, wire);
          if (event.session_id !== session || (event.schema_version !== undefined && event.schema_version !== 1))
            throw new AgentStreamError('Unsupported event schema or session scope', 400);
          const next = BigInt(wire.sequence);
          if (sequence !== undefined && next > sequence + 1n) throw new AgentStreamError('Event gap requires a fresh snapshot', 409);
          if (sequence === undefined || next > sequence) { await options.onEvent(event); sequence = next; cursor = wire.cursor; }
        }
        data = []; eventType = '';
      };
      while (!options.signal.aborted) {
        const chunk = await reader.read();
        if (chunk.done) break;
        buffer += decoder.decode(chunk.value, { stream: true });
        if (buffer.length > 16 * 1024 * 1024) throw new AgentStreamError('SSE frame exceeds client limit', 413);
        let newline: number;
        while ((newline = buffer.indexOf('\n')) >= 0) {
          const line = buffer.slice(0, newline).replace(/\r$/, ''); buffer = buffer.slice(newline + 1);
          if (!line) { await emit(); delay = 500; }
          else if (line.startsWith('event:')) eventType = line.slice(6).trim();
          else if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''));
          else if (line.startsWith('id:')) { /* The validated data envelope owns the cursor. */ }
        }
      }
    } catch (error) {
      if (options.signal.aborted) return;
      // Auth, bad/expired cursors and incompatible schemas need caller intervention (usually a fresh snapshot).
      if (error instanceof AgentStreamError && error.status >= 400 && error.status < 500 && error.status !== 429) throw error;
      if (!(error instanceof TypeError) && !(error instanceof AgentStreamError)) throw error;
      await options.onUnavailable?.();
    } finally { await reader?.cancel().catch(() => {}); reader?.releaseLock(); }
    if (!options.signal.aborted) {
      options.onConnection?.('reconnecting'); await pause(delay, options.signal); delay = Math.min(delay * 2, 10000);
    }
  }
}

/** Execution endings (including historical turn.ended) never determine a logical turn outcome. */
export function isAgentTurnOutcome(event: AgentSessionEvent, turnId: string): boolean {
  return event.data.turn_id === turnId &&
    ['turn.completed', 'turn.failed', 'turn.cancelled', 'turn.interrupted', 'turn.requires_action'].includes(event.type);
}

/** Root-turn helper. Suspended/failed/interrupted are explicit outcomes, never inferred success. */
export async function waitForAgentTurn(session: string, turnId: string, signal: AbortSignal): Promise<AgentSessionEvent> {
  while (!signal.aborted) {
    const turn = await getAgentTurn(session, turnId, signal);
    if (['completed', 'failed', 'cancelled'].includes(turn.status)) return { session_id: session, type: 'turn.' + turn.status, data: { turn_id: turnId, status: turn.status } };
    await pause(250, signal);
  }
  throw new DOMException('Waiting for Turn was aborted; execution continues', 'AbortError');
}

export interface AgentTurnOutput { turn_status: string; output_available: boolean; data: FinalOutputMessage[]; next_cursor: null; has_more: false }
export const getAgentTurnOutput = async (session: string, turn: string, _after = '', signal?: AbortSignal): Promise<AgentTurnOutput> => {
  const run = await managedRequest<DurableRun>(session, 'run', { runId: turn }, 'read', signal);
  const output = obj(run.output);
  const content = typeof run.output === 'string' ? [{ type: 'text', text: run.output }] :
    Array.isArray(output.content) ? output.content as Record<string, unknown>[] : typeof output.text === 'string' ? [{ type: 'text', text: output.text }] : [];
  const available = run.status === 'SUCCEEDED' && run.output != null;
  return { turn_status: status(run.status), output_available: available,
    data: available ? [{ id: run.runId, content }] : [], next_cursor: null, has_more: false };
};
