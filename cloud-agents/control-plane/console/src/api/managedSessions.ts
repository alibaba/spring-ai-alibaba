/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { authHeaders, readApiError } from './http';

export interface ManagedSession {
  id: string;
  ownerId?: string;
  runtimeKind?: string;
  agentId: string;
  agentOwnerId?: string;
  agentVersion?: number | null;
  agentRefType?: string;
  agentOverridesJson?: string | null;
  environmentId: string;
  memoryStoreIds?: string[];
  vaultIds?: string[];
  status: string;
  stopReason?: Record<string, unknown> | null;
  createdAt: number;
  updatedAt: number;
  archivedAt?: number | null;
  externalKey?: string | null;
  title?: string | null;
  metadata?: Record<string, string>;
  runtimeStatus?: string;
  configurationRevision?: string;
  lifecycleCommandId?: string;
  cleanupStatus?: string;
}

export interface CreateManagedSessionRequest {
  agent: string | { type?: string; id: string; version?: number };
  /** Optional when the agent has defaultEnvironmentId. */
  environmentId?: string;
  title?: string | null;
  metadata?: Record<string, string>;
}

export interface UpdateManagedSessionRequest {
  title?: string | null;
  metadata?: Record<string, string>;
}

export type ManagedSessionListStatus = 'active' | 'archived' | 'all';

/** Parsed from product `externalKey` = `agent-task|{agentTaskId}`. */
export interface AgentTaskSessionRef {
  agentTaskId: string;
}

export function parseAgentTaskExternalKey(key?: string | null): AgentTaskSessionRef | null {
  if (!key || !key.startsWith('agent-task|')) return null;
  const [agentTaskId, ...extra] = key.slice('agent-task|'.length).split('|');
  if (!agentTaskId || extra.length > 0) return null;
  return { agentTaskId };
}

export function isAgentTaskSession(s: Pick<ManagedSession, 'externalKey'>): boolean {
  return parseAgentTaskExternalKey(s.externalKey) != null;
}

export function agentTaskDetailPath(ref: AgentTaskSessionRef): string {
  return `/control/tasks/${encodeURIComponent(ref.agentTaskId)}`;
}


export interface ManagedSessionWire {
  id: string; agentId: string; environmentId: string; definitionVersion: string;
  lifecycle: 'active' | 'archived' | 'deleted'; createdAt: number;
  metadata: { title?: string | null; metadata?: Record<string, string> };
  resource: Record<string, unknown>;
  snapshot: { runs: Array<{ status: string }> };
}
export function managedLifecyclePending(session: Pick<ManagedSession, 'cleanupStatus'>): boolean {
  return session.cleanupStatus === 'stopping' || session.cleanupStatus === 'cleaning';
}

const base = '/v1/sessions';
const path = (id: string) => `${base}/${encodeURIComponent(id)}`;
async function request<T>(url: string, init: RequestInit = {}): Promise<T> {
  const response = await fetch(url, { ...init, headers: { ...authHeaders(), 'Content-Type': 'application/json', ...init.headers } });
  if (!response.ok) throw await readApiError(response, 'Session request failed');
  return response.status === 204 ? undefined as T : response.json() as Promise<T>;
}

export function managedSessionCreateBody(req: CreateManagedSessionRequest): Record<string, unknown> {
  if (Object.entries(req).some(([key, value]) => value !== undefined && !['agent', 'environmentId', 'title', 'metadata'].includes(key)))
    throw new Error('unsupported_capability: Only agent, environment, title and metadata are supported');
  return { agent: typeof req.agent === 'string' ? req.agent : { type: 'agent', id: req.agent.id, version: req.agent.version },
    environmentId: req.environmentId, title: req.title, metadata: req.metadata };
}

export function normalizeManagedSession(value: ManagedSessionWire): ManagedSession {
  if (!value.agentId || !value.definitionVersion || !value.lifecycle || !Array.isArray(value.snapshot?.runs))
    throw new Error('Unsupported Managed Session resource schema');
  const resource = value.resource ?? {};
  const runs = value.snapshot.runs;
  return { id: value.id, runtimeKind: 'managed', agentId: value.agentId, environmentId: value.environmentId,
    agentVersion: typeof resource.agentVersion === 'number' ? resource.agentVersion : undefined,
    status: value.lifecycle, runtimeStatus: runs[runs.length - 1]?.status.toLowerCase() ?? 'idle',
    title: value.metadata?.title ?? resource.title as string | undefined,
    metadata: value.metadata?.metadata ?? resource.metadata as Record<string, string> | undefined,
    configurationRevision: value.definitionVersion, createdAt: value.createdAt, updatedAt: value.createdAt,
    externalKey: resource.externalKey as string | undefined,
    memoryStoreIds: resource.memoryStoreIds as string[] | undefined, vaultIds: resource.vaultIds as string[] | undefined };
}

export function managedRequest<T>(id: string, operation: string, payload: unknown = {}, key: string = crypto.randomUUID(), signal?: AbortSignal): Promise<T> {
  return request(`${path(id)}/requests`, { method: 'POST', signal,
    headers: { 'Idempotency-Key': key }, body: JSON.stringify({ operation, payload }) });
}

export async function createManagedSession(req: CreateManagedSessionRequest, idempotencyKey = crypto.randomUUID()): Promise<ManagedSession> {
  return normalizeManagedSession(await request<ManagedSessionWire>(base, { method: 'POST',
    headers: { 'Idempotency-Key': idempotencyKey }, body: JSON.stringify(managedSessionCreateBody(req)) }));
}

export async function listManagedSessions(agentId?: string, lifecycle: ManagedSessionListStatus = 'active'): Promise<ManagedSession[]> {
  const sessions: ManagedSession[] = [];
  let after: string | null = null;
  do {
    const query: URLSearchParams = new URLSearchParams({ limit: '100', ...(after ? { after } : {}) });
    const page: { data: ManagedSessionWire[]; nextCursor: string | null } = await request<{ data: ManagedSessionWire[]; nextCursor: string | null }>(`${base}?${query}`);
    sessions.push(...page.data.map(normalizeManagedSession).filter(value =>
      (!agentId || value.agentId === agentId) && (lifecycle === 'all' || value.status === lifecycle)));
    if (page.nextCursor && page.nextCursor === after) throw new Error('Session cursor did not advance');
    after = page.nextCursor;
  } while (after);
  return sessions;
}

export async function getManagedSession(id: string): Promise<ManagedSession> {
  return normalizeManagedSession(await request<ManagedSessionWire>(path(id)));
}
export async function updateManagedSession(id: string, req: UpdateManagedSessionRequest): Promise<ManagedSession> {
  return normalizeManagedSession(await managedRequest(id, 'metadata', req));
}
export async function archiveManagedSession(id: string): Promise<ManagedSession> {
  return normalizeManagedSession(await managedRequest(id, 'lifecycle', { state: 'archived' }));
}
export async function restoreManagedSession(id: string): Promise<ManagedSession> {
  return normalizeManagedSession(await managedRequest(id, 'lifecycle', { state: 'active' }));
}
export async function deleteManagedSession(id: string): Promise<ManagedSession> {
  return normalizeManagedSession(await managedRequest(id, 'lifecycle', { state: 'deleted' }));
}
