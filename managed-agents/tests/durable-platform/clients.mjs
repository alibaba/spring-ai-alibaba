// Copyright 2024-2026 the original author or authors. Apache-2.0.
import assert from 'node:assert/strict';
import { ServiceClient } from '../../control-plane/sdk/dsh/dist/service-client.js';
const [base, session, run] = process.argv.slice(2);
const client = new ServiceClient(base, { apiToken: process.env.MANAGED_AGENTS_TEST_TOKEN, tenant: 'tenant', namespace: 'default' }).managedSessions();
assert.equal((await client.run(session, run)).status, 'SUCCEEDED');
const first = await client.events(session, null, 1);
assert.equal(first.events.length, 1);
assert.equal(first.events[0].session.sessionId, session);
let observed = false;
for await (const event of client.stream(session, first.cursor)) {
  assert.equal(event.schemaVersion, '1');
  assert.ok(BigInt(event.sequence) > BigInt(first.events[0].sequence));
  observed = true; break;
}
assert.ok(observed);
console.log('DSH Durable client: Run and resumed SSE passed');
