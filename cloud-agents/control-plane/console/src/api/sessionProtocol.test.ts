import { afterEach, expect, it, vi } from 'vitest';
import { decodeSessionEvent, getAgentTurnOutput, streamAgentSession, type DurableEvent } from './agentSessions';
vi.mock('./auth', () => ({ getToken: () => null }));
afterEach(() => vi.unstubAllGlobals());
const event: DurableEvent = { schemaVersion: '1', eventId: 'answer', session: { namespace: 'n', sessionId: 's' }, runId: 'r', sequence: '9007199254740993', cursor: 'opaque', type: 'message.completed', data: { messageId: 'message', text: 'committed' } };
it('validates scopes and string sequences without JavaScript precision loss', () => {
  expect(decodeSessionEvent('s', event)).toMatchObject({ id: 'answer', cursor: 'opaque', type: 'item.completed', data: { turn_id: 'r' } });
  expect(() => decodeSessionEvent('other', event)).toThrow('scope');
  expect(() => decodeSessionEvent('s', { ...event, cursor: 'bad\nid' })).toThrow('scope');
});
it('starts from the snapshot cursor and resumes after successfully applied events', async () => {
  vi.useFakeTimers();
  const controller = new AbortController(); let calls = 0;
  const send = vi.fn(async (_url: string, init?: RequestInit) => {
    calls++;
    expect(new Headers(init?.headers).get('Last-Event-ID')).toBe(calls === 1 ? 'snapshot' : 'opaque');
    if (calls === 2) { controller.abort(); return new Response(''); }
    return new Response(`id: opaque\ndata: ${JSON.stringify(event)}\n\n`);
  }); vi.stubGlobal('fetch', send);
  const applied = vi.fn();
  const promise = streamAgentSession('s', { signal: controller.signal, after: 'snapshot', onEvent: applied });
  await vi.runAllTimersAsync(); await promise;
  expect(applied).toHaveBeenCalledTimes(1); expect(calls).toBe(2); vi.useRealTimers();
});
it('reads the final Run output without treating preview or failure as success', async () => {
  vi.stubGlobal('fetch', vi.fn().mockResolvedValueOnce(new Response(JSON.stringify({ runId: 'r', status: 'SUCCEEDED', output: { content: [{ type: 'text', text: 'final' }] } })))
    .mockResolvedValueOnce(new Response(JSON.stringify({ runId: 'r', status: 'FAILED', output: 'partial', error: 'failed' }))));
  expect(await getAgentTurnOutput('s', 'r')).toMatchObject({ output_available: true, data: [{ content: [{ text: 'final' }] }] });
  expect(await getAgentTurnOutput('s', 'r')).toMatchObject({ output_available: false, turn_status: 'failed', data: [] });
});
