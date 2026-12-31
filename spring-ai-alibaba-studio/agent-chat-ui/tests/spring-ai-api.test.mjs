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

async function withOpenStream(body, check, path = '/graph_run_sse') {
  let responseClosed;
  const server = createServer((request, response) => {
    assert.equal(request.method, 'POST');
    assert.equal(request.url, path);
    responseClosed = once(response, 'close', {
      signal: AbortSignal.timeout(2000),
    }).then(
      () => true,
      () => false,
    );
    response.writeHead(200, { 'Content-Type': 'text/event-stream' });
    response.write(body);
  });
  server.listen(0, '127.0.0.1');
  try {
    await once(server, 'listening');
    const client = new SpringAIApiClient(
      `http://127.0.0.1:${server.address().port}`,
    );
    await check(client);
    assert.equal(await responseClosed, true, 'server response did not close');
  } finally {
    server.closeAllConnections();
    await new Promise((resolve) => server.close(resolve));
  }
}

test('graph stream closes the HTTP response after a workflow error', async () => {
  await withOpenStream(
    'event:error\ndata:{"error":true,"errorMessage":"node failed"}\n\n',
    async (client) => {
      const stream = client.runGraphStream('graph', 'user', 'thread', {
        messageType: 'user',
        content: 'hello',
      });
      await assert.rejects(stream.next(), { message: 'node failed' });
    },
  );
});

test('caller abort still rejects the pending read and closes the response', async () => {
  await withOpenStream(
    `data:${JSON.stringify(runEvent)}\n\n`,
    async (client) => {
      const controller = new AbortController();
      const stream = client.runGraphStream(
        'graph',
        'user',
        'thread',
        { messageType: 'user', content: 'hello' },
        controller.signal,
      );
      assert.deepEqual(await stream.next(), { value: runEvent, done: false });
      const next = stream.next();
      controller.abort();
      await assert.rejects(next, { name: 'AbortError' });
    },
  );
});

test('graph stream preserves the workflow error if cancel fails', async (t) => {
  const source = new ReadableStream({
    start(controller) {
      controller.enqueue(
        new TextEncoder().encode(
          'data:{"error":true,"errorMessage":"node failed"}\n\n',
        ),
      );
    },
    cancel() {
      throw new Error('transport cancel failed');
    },
  });
  t.mock.method(globalThis, 'fetch', async () => new Response(source));
  const client = new SpringAIApiClient('https://example.invalid');
  const stream = client.runGraphStream('graph', 'user', 'thread', {
    messageType: 'user',
    content: 'hello',
  });
  await assert.rejects(stream.next(), { message: 'node failed' });
  assert.equal(source.locked, false);
});

test('graph stream releases the reader without canceling at EOF', async (t) => {
  const source = new ReadableStream({
    start(controller) {
      controller.close();
    },
  });
  const reader = source.getReader();
  const cancel = t.mock.method(reader, 'cancel');
  const response = { ok: true, body: { getReader: () => reader } };
  t.mock.method(globalThis, 'fetch', async () => response);
  const client = new SpringAIApiClient('https://example.invalid');
  const stream = client.runGraphStream('graph', 'user', 'thread', {
    messageType: 'user',
    content: 'hello',
  });
  assert.deepEqual(await stream.next(), { value: undefined, done: true });
  assert.equal(cancel.mock.callCount(), 0);
  assert.equal(source.locked, false);
});

function runAgent(client, signal) {
  return client.runAgentStream(
    'agent',
    'user',
    'thread',
    {
      messageType: 'user',
      content: 'hello',
    },
    signal,
  );
}

function resumeAgent(client, signal) {
  return client.resumeAgentStream('agent', 'user', 'thread', [], signal);
}

for (const [name, stream, path] of [
  ['agent run', runAgent, '/run_sse'],
  ['agent resume', resumeAgent, '/resume_sse'],
]) {
  test(`${name} yields preceding output and rejects a backend execution failure`, async (t) => {
    t.mock.method(
      globalThis,
      'fetch',
      async () =>
        new Response(
          `data:${JSON.stringify(runEvent)}\n\nevent:error\ndata:{"error":true,"errorMessage":"agent failed"}\n\n`,
        ),
    );
    const iterator = stream(new SpringAIApiClient('https://example.invalid'));
    assert.deepEqual(await iterator.next(), { value: runEvent, done: false });
    await assert.rejects(iterator.next(), { message: 'agent failed' });
  });

  test(`${name} rejects the serialization error and closes the HTTP response`, async () => {
    await withOpenStream(
      'data:{"error":"Failed to serialize response"}\n\n',
      async (client) => {
        await assert.rejects(stream(client).next(), {
          message: 'Failed to serialize response',
        });
      },
      path,
    );
  });

  test(`${name} still skips malformed JSON and yields successful output`, async (t) => {
    t.mock.method(
      globalThis,
      'fetch',
      async () =>
        new Response(`data:not-json\n\ndata:${JSON.stringify(runEvent)}\n\n`),
    );
    assert.deepEqual(
      await Array.fromAsync(
        stream(new SpringAIApiClient('https://example.invalid')),
      ),
      [runEvent],
    );
  });
}

test('agent stream preserves the server error if reader cancellation fails', async (t) => {
  const source = new ReadableStream({
    start(controller) {
      controller.enqueue(
        new TextEncoder().encode(
          'data:{"error":true,"errorMessage":"agent failed"}\n\n',
        ),
      );
    },
    cancel() {
      throw new Error('transport cancel failed');
    },
  });
  t.mock.method(globalThis, 'fetch', async () => new Response(source));
  await assert.rejects(
    runAgent(new SpringAIApiClient('https://example.invalid')).next(),
    {
      message: 'agent failed',
    },
  );
  assert.equal(source.locked, false);
});

test('agent session requests keep the full agent name in one URL segment', async () => {
  const requests = [];
  const server = createServer((request, response) => {
    requests.push([request.method, request.url]);
    response.writeHead(200, { 'Content-Type': 'application/json' });
    response.end('{}');
  });
  server.listen(0, '127.0.0.1');
  try {
    await once(server, 'listening');
    const client = new SpringAIApiClient(
      `http://127.0.0.1:${server.address().port}`,
    );
    const name = 'C# tutor';
    await client.listSessions(name, 'user');
    await client.createSession(name, 'user');
    await client.createSessionWithId(name, 'user', 'thread');
    await client.getSession(name, 'user', 'thread');
    await client.deleteSession(name, 'user', 'thread');
    await client.listSessions('FAQ?', 'user');
    await client.listSessions('assistant', 'user');

    const threads = '/apps/C%23%20tutor/users/user/threads';
    assert.deepEqual(requests, [
      ['GET', threads],
      ['POST', threads],
      ['POST', `${threads}/thread`],
      ['GET', `${threads}/thread`],
      ['DELETE', `${threads}/thread`],
      ['GET', '/apps/FAQ%3F/users/user/threads'],
      ['GET', '/apps/assistant/users/user/threads'],
    ]);
  } finally {
    await new Promise((resolve) => server.close(resolve));
  }
});
