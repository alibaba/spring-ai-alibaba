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
import assert from 'node:assert/strict'
import { createServer, type IncomingMessage, type ServerResponse } from 'node:http'
import { test } from 'node:test'
import { ServiceClient } from '../src/service-client.ts'

async function withServer(handler: (request: IncomingMessage, response: ServerResponse) => void, work: (client: ServiceClient) => Promise<void>) {
    const server = createServer(handler)
    await new Promise<void>(resolve => server.listen(0, '127.0.0.1', resolve))
    const address = server.address()
    assert.ok(address && typeof address !== 'string')
    try { await work(new ServiceClient(`http://127.0.0.1:${address.port}`, { apiKey: 'original-key', tenant: 'tenant', namespace: 'namespace' })) }
    finally { server.closeAllConnections(); await new Promise<void>(resolve => server.close(() => resolve())) }
}
function identity(request: IncomingMessage) {
    assert.equal(request.headers['x-api-key'], 'original-key')
    assert.equal(request.headers['x-managed-agents-tenant'], 'tenant')
    assert.equal(request.headers['x-managed-agents-namespace'], 'namespace')
    assert.equal(request.headers['x-managed-agents-internal-token'], undefined)
}

test('Durable requests preserve original identity, run IDs and retry keys', async () => {
    const calls: Array<{ path: string; body: unknown; key: unknown }> = []
    await withServer((request, response) => {
        identity(request)
        assert.equal(request.headers['managed-agents-extensions'], undefined)
        let text = ''; request.on('data', chunk => text += chunk)
        request.on('end', () => { calls.push({ path: request.url!, body: text ? JSON.parse(text) : undefined, key: request.headers['idempotency-key'] }); response.end('{}') })
    }, async transport => {
        const client = transport.managedSessions()
        await client.createSession({ agent: 'agent' }, 'create')
        await client.submit('session/one', 'hello', 'submit')
        assert.deepEqual(calls.at(-1), { path:'/v1/sessions/session%2Fone/requests', body:{operation:'submit',payload:{input:'hello'}},key:'submit' })
        await client.cancel('session/one', 'run', 'cancel')
        assert.deepEqual(calls.at(-1)?.body,{operation:'cancel',payload:{runId:'run'}})
        await client.respond('session/one','run','interaction:approve',true,'approval')
        await client.restore('session/one',42,43,'restore')
        assert.deepEqual(calls.at(-1)?.body,{operation:'restore',payload:{position:42,expectedPosition:43}})
        await client.events('session/one','opaque',100)
        assert.ok(calls.at(-1)?.path.includes('cursor=opaque'))
        assert.throws(()=>client.submit('session','hello',''),/Idempotency-Key/)
    })
})

test('Durable SSE resumes from a cursor, preserves large sequences and rejects foreign Sessions', async () => {
    const value={schemaVersion:'1',eventId:'event',session:{namespace:'namespace',sessionId:'session'},runId:'run',sequence:'9007199254740993',cursor:'next',type:'run.succeeded',data:{}}
    await withServer((request,response)=>{
        identity(request); assert.equal(request.headers['last-event-id'],'previous')
        response.writeHead(200,{'Content-Type':'text/event-stream'})
        response.end('data: '+JSON.stringify(value)+'\n\n')
    },async transport=>{
        const events=[]; for await (const event of transport.managedSessions().stream('session','previous')) events.push(event)
        assert.equal(events[0].sequence,'9007199254740993')
        await assert.rejects(async()=>{for await (const event of transport.managedSessions().stream('foreign','previous')) void event},/another Session/)
    })
})


test('midstream resync requires a fresh snapshot', async () => {
    await withServer((_request, response) => {
        response.writeHead(200, { 'Content-Type': 'text/event-stream' })
        response.end('event: resync\ndata: {}\n\n')
    }, async transport => {
        await assert.rejects(async () => {
            for await (const event of transport.managedSessions().stream('session', 'expired')) void event
        }, /CURSOR_EXPIRED|fresh Session snapshot/)
    })
})
