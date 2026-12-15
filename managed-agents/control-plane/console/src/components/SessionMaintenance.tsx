// Copyright 2024-2026 the original author or authors. Apache-2.0.
import { useState } from 'react';
import { ApiError } from '../api/http';
import { AgentCheckpoint, AgentSessionCapabilities, forkAgentSession, getAgentBudget, listAgentCheckpoints, restoreAgentCheckpoint, setAgentBudget } from '../api/agentSessions';

export default function SessionMaintenance({ sessionId, capabilities, readOnly }: { sessionId: string; capabilities: AgentSessionCapabilities; readOnly: boolean }) {
  const [records, setRecords] = useState<AgentCheckpoint[]>([]);
  const [selected, setSelected] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [calls, setCalls] = useState(100);
  const storageKey = 'durable-checkpoint:' + sessionId;
  async function run(action: () => Promise<void>) {
    setBusy(true); setError(''); setMessage('');
    try { await action(); } catch (e) { setError(e instanceof Error ? e.message : String(e)); } finally { setBusy(false); }
  }
  async function restore(fork: boolean) {
    const saved = sessionStorage.getItem(storageKey);
    const operation: { key: string; position: string; expected: string; fork: boolean } = saved ? JSON.parse(saved)
      : { key: crypto.randomUUID(), position: selected, expected: records[0]?.headPosition, fork };
    let branch = '';
    if (!operation.position) throw new Error('Select a checkpoint');
    sessionStorage.setItem(storageKey, JSON.stringify(operation));
    try {
      if (operation.fork) branch = (await forkAgentSession(sessionId, operation.position, operation.key)).id;
      else await restoreAgentCheckpoint(sessionId, operation.position, operation.expected, operation.key);
    } catch (error) {
      if (error instanceof ApiError && error.status >= 400 && error.status < 500 && ![408, 429].includes(error.status)) sessionStorage.removeItem(storageKey);
      throw error;
    }
    sessionStorage.removeItem(storageKey);
    setRecords([]); setSelected('');
    setMessage(branch ? 'Created session ' + branch : 'Checkpoint installed. External effects have not been undone.');
  }
  return <details><summary>Checkpoints and model budget</summary>
    {capabilities.capabilities.checkpoints && <section>
      <button disabled={busy} onClick={() => void run(async () => {
        const rows = await listAgentCheckpoints(sessionId); setRecords(rows); setSelected('');
      })}>Load checkpoints</button>
      {records.map(record => <label key={record.position} style={{ display: 'block' }}>
        <input type="radio" name={'checkpoint-' + sessionId} checked={selected === record.position} onChange={() => setSelected(record.position)} />Position {record.position}
      </label>)}
      {records.length > 0 && records.length % 100 === 0 && <button disabled={busy} onClick={() => void run(async () => {
        const next = await listAgentCheckpoints(sessionId, records[records.length - 1].position); setRecords([...records, ...next]);
      })}>Load more</button>}
      <p>Restore requires an idle session. It restores Agent and application state. External files and tool effects are unchanged.</p>
      {!readOnly && <>
        <button disabled={busy || !selected} onClick={() => void run(() => restore(false))}>Restore checkpoint</button>
        <button disabled={busy || !selected} onClick={() => void run(() => restore(true))}>Fork</button>
        <button disabled={busy || !sessionStorage.getItem(storageKey)} onClick={() => void run(() => restore(false))}>Retry unconfirmed request</button>
      </>}
    </section>}
    {capabilities.capabilities.budget && <section>
      <p>Maximum model calls per Run. Changing the Session limit takes effect before the next model call; a Run's admitted limit also applies.</p>
      <input aria-label="Model call limit" type="number" min={1} max={1000} value={calls} onChange={e => setCalls(Number(e.target.value))} />
      <button disabled={busy} onClick={() => void run(async () => { setCalls((await getAgentBudget(sessionId)).maxModelCalls); })}>Read limit</button>
      {!readOnly && <button disabled={busy} onClick={() => void run(async () => {
        if (!Number.isInteger(calls) || calls < 1 || calls > 1000) throw new Error('Model call limit must be 1..1000');
        const current = await getAgentBudget(sessionId); await setAgentBudget(sessionId, calls, current.revision); setMessage('Model call limit saved.');
      })}>Save limit</button>}
    </section>}
    {error && <p role="alert">{error}</p>}{message && <p role="status">{message}</p>}
  </details>;
}
