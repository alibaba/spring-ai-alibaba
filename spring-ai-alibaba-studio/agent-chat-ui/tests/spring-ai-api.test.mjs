import assert from 'node:assert/strict';
import { once } from 'node:events';
import { createServer } from 'node:http';
import test from 'node:test';

import SpringAIApiClient from '../src/lib/spring-ai-api.ts';

const runEvent = {
  node: 'first',
  agent: 'test',
  message: null,
  tokenUsage: null,
  chunk: 'started',
};

async function withGraphStream(body, check) {
  const server = createServer((request, response) => {
    assert.equal(request.method, 'POST');
    assert.equal(request.url, '/graph_run_sse');
    response.writeHead(200, { 'Content-Type': 'text/event-stream' });
    response.end(body);
  });
  server.listen(0, '127.0.0.1');
  try {
    await once(server, 'listening');
    const client = new SpringAIApiClient(
      `http://127.0.0.1:${server.address().port}`,
    );
    await check(
      client.runGraphStream('graph', 'user', 'thread', {
        messageType: 'user',
        content: 'hello',
      }),
    );
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
}

test('graph stream rejects a workflow error after yielding earlier output', async () => {
  await withGraphStream(
    `data:${JSON.stringify(runEvent)}\n\nevent:error\ndata:{"error":true,"errorMessage":"node failed"}\n\n`,
    async (stream) => {
      assert.deepEqual(await stream.next(), { value: runEvent, done: false });
      await assert.rejects(stream.next(), { message: 'node failed' });
    },
  );
});

test('graph stream rejects the backend serialization error payload', async () => {
  await withGraphStream(
    'data:{"error":"Failed to serialize response"}\n\n',
    async (stream) => {
      await assert.rejects(stream.next(), {
        message: 'Failed to serialize response',
      });
    },
  );
});

test('graph stream still ignores malformed JSON and completes normally', async () => {
  await withGraphStream(
    `data:not-json\n\ndata:${JSON.stringify(runEvent)}\n\n`,
    async (stream) => {
      assert.deepEqual(await Array.fromAsync(stream), [runEvent]);
    },
  );
});
