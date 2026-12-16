/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import type { ServiceData } from './service-client.js'

export interface DurableEvent {
    schemaVersion: '1'; eventId: string; session: { namespace: string; sessionId: string };
    runId: string | null; sequence: string; cursor: string; type: string; data: ServiceData;
}
export interface RunReceipt { requestId: string; runId: string }
interface Transport {
    request<T>(path: string, method?: string, body?: unknown, key?: string, revision?: number, signal?: AbortSignal): Promise<T>
    stream(path: string, after?: string, signal?: AbortSignal): AsyncGenerator<DurableEvent>
}
const root = '/v1/sessions'
const path = (id: string) => {
    if (!id?.trim() || id === '.' || id === '..') throw new Error('Invalid Session ID')
    return root + '/' + encodeURIComponent(id)
}
const key = (id: string) => {
    if (!id?.trim() || id.length > 256) throw new Error('Idempotency-Key needs 1..256 characters')
    return id
}

/** Durable Java Managed API. Product Endpoint/Team APIs remain on ServiceClient. */
export class ManagedSessionClient {
    constructor(private readonly transport: Transport) {}
    createSession(definition: ServiceData, requestId: string) { return this.transport.request<ServiceData>(root, 'POST', definition, key(requestId)) }
    getSession(id: string) { return this.transport.request<ServiceData>(path(id)) }
    sessions(after = '', limit = 100) { return this.transport.request<ServiceData>(root + '?' + new URLSearchParams({ after, limit: String(limit) })) }
    request<T = ServiceData>(session: string, operation: string, payload: unknown, requestId: string, signal?: AbortSignal) {
        return this.transport.request<T>(path(session) + '/requests', 'POST', { operation, payload }, key(requestId), undefined, signal)
    }
    submit(session: string, input: string | ServiceData, requestId: string) { return this.request<RunReceipt>(session, 'submit', { input }, requestId) }
    run(session: string, runId: string) { return this.request(session, 'run', { runId }, 'read') }
    snapshot(session: string) { return this.request(session, 'snapshot', {}, 'read') }
    capabilities(session: string) { return this.request(session, 'capabilities', {}, 'read') }
    cancel(session: string, runId: string, requestId: string) { return this.request(session, 'cancel', { runId }, requestId) }
    signal(session: string, runId: string, signalKey: string, value: unknown, requestId: string) {
        return this.request(session, 'signal', { runId, key: signalKey, value }, requestId)
    }
    respond(session: string, runId: string, interactionId: string, response: unknown, requestId: string) {
        return this.request(session, 'respond', { runId, interactionId, response }, requestId)
    }
    steer(session: string, runId: string, input: string | ServiceData, requestId: string) { return this.request(session, 'steer', { runId, input }, requestId) }
    inject(session: string, runId: string, input: string | ServiceData, requestId: string) { return this.request(session, 'inject', { runId, input }, requestId) }
    resume(session: string, runId: string, waitingKey: string, expectedRevision: number, requestId: string) { return this.request(session, 'resume', { runId, waitingKey, expectedRevision }, requestId) }
    restore(session: string, position: number, expectedPosition: number, requestId: string) { return this.request(session, 'restore', { position, expectedPosition }, requestId) }
    fork(session: string, position: number, targetSessionId: string, requestId: string) { return this.request(session, 'fork', { position, targetSessionId }, requestId) }
    events(session: string, cursor: string | null = null, limit = 100) {
        if (!Number.isInteger(limit) || limit < 1 || limit > 1000) throw new Error('Invalid page limit')
        return this.transport.request<{ events: DurableEvent[]; cursor: string; highWatermark: string }>(path(session) + '/events?' + new URLSearchParams({ ...(cursor === null ? {} : { cursor }), limit: String(limit) }))
    }
    async *stream(session: string, cursor = '', signal?: AbortSignal) {
        for await (const event of this.transport.stream(path(session) + '/events/stream', cursor, signal)) {
            if (event.session.sessionId !== session) throw new Error('Event belongs to another Session')
            yield event
        }
    }
}
