/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy at http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import { useEffect, useState } from 'react';
import { managedRequest } from '../api/managedSessions';
import type { OperationView, RecoveryView } from '../api/durableOperations';

interface Run {
  runId: string; status: string; revision: number; inputRevision: number;
  operations: OperationView[]; waiting?: { key: string }; recovery?: RecoveryView;
  remaining?: { tokens?: number; modelCalls?: number };
}
interface Job {
  jobId: string; parentId: string; threadId: string; status: string; mode: string; reason?: string;
}

export default function RunDiagnostics({ session, runId, status, commands, onSelect }: {
  session: string; runId: string; status?: string; commands: string[]; onSelect: (id: string) => void;
}) {
  const [open, setOpen] = useState(false);
  const [run, setRun] = useState<Run>();
  const [jobs, setJobs] = useState<Job[]>([]);
  const [input, setInput] = useState('');
  const [error, setError] = useState('');
  const [version, setVersion] = useState(0);
  const [busy, setBusy] = useState(false);
  const canQueryJobs = commands.includes('jobs');
  useEffect(() => {
    if (!open) return;
    const ctrl = new AbortController();
    const read = async () => {
      setError('');
      const result = await managedRequest<Run>(session, 'run', { runId }, 'read', ctrl.signal);
      if (ctrl.signal.aborted) return;
      setRun(result);
      if (!canQueryJobs) return;
      const list: Job[] = [];
      let cursor: string | undefined;
      do {
        const page: {items: Job[]; cursor?: string} = await managedRequest(session, 'jobs', { parentId: runId, cursor }, 'read', ctrl.signal);
        list.push(...page.items);
        if (cursor && page.cursor === cursor) throw new Error('Job cursor did not advance');
        cursor = page.cursor;
      } while (cursor && !ctrl.signal.aborted);
      if (!ctrl.signal.aborted) setJobs(list);
    };
    void read().catch(e => { if (!ctrl.signal.aborted) { setError(String(e)); setRun(undefined); setJobs([]); } });
    return () => ctrl.abort();
  }, [session, runId, open, status, version, canQueryJobs]);
  const command = async (op: string) => {
    if (!run || busy) return;
    setBusy(true); setError('');
    try {
      if (op === 'evaluation') {
        const trace = await managedRequest(session, op, { runId });
        const a = document.createElement('a');
        a.href = URL.createObjectURL(new Blob([JSON.stringify(trace, null, 2)], { type: 'application/json' }));
        a.download = 'evaluation-' + runId + '.json';
        a.click(); setTimeout(() => URL.revokeObjectURL(a.href), 1000);
      } else {
        await managedRequest(session, op, { runId, expectedInputRevision: run.inputRevision,
          ...(op === 'editQueued' ? { input } : {}), ...(op === 'resume' ? { expectedRevision: run.revision } : {}) });
        setInput(''); setVersion(v => v + 1);
      }
    } catch (e) { setError(String(e)); } finally { setBusy(false); }
  };
  return <details onToggle={e => setOpen(e.currentTarget.open)}>
    <summary>Execution details</summary>
    <button onClick={() => setVersion(v => v + 1)}>Refresh</button>
    {error && <p role="alert">{error}</p>}
    {run && <>
      <p>{run.status} {run.waiting?.key} · {run.remaining?.modelCalls ?? '∞'} model calls left · {run.remaining?.tokens ?? '∞'} tokens left</p>
      {!!run.recovery?.consecutiveLostRuns && <p>Lost workers since last progress · {run.recovery.consecutiveLostRuns} / {run.recovery.maxLostRuns}</p>}
      {run.status === 'QUEUED' && commands.includes('editQueued') && <>
        <input aria-label="Replacement message" value={input} onChange={e => setInput(e.target.value)} />
        <button disabled={busy || !input.trim()} onClick={() => void command('editQueued')}>Update queued message</button>
        <button disabled={busy} onClick={() => void command('withdrawQueued')}>Withdraw</button>
      </>}
      {run.status === 'PAUSED' && commands.includes('resume') && <button disabled={busy} onClick={() => void command('resume')}>Resume</button>}
      {['RUNNING', 'WAITING'].includes(run.status) && commands.includes('pause') && <button disabled={busy} onClick={() => void command('pause')}>Pause</button>}
      {run.status === 'SUCCEEDED' && commands.includes('evaluation') && <button disabled={busy} onClick={() => void command('evaluation')}>Export input and output for evaluation</button>}
      {jobs.map(job => <p key={job.jobId}><button onClick={() => onSelect(job.jobId)}>{job.jobId.slice(0, 12)}</button> · {job.mode} · {job.status} {job.reason}</p>)}
      {run.operations?.map(op => <details key={op.operationId}>
        <summary>{op.kind} · {op.name} · {op.status} · {op.attempts.length} attempts</summary>
        {op.toolRecovery && <p>{op.toolRecovery.state === 'checking'
          ? "Checking the original job · " + op.toolRecovery.failures + " consecutive lookup failures"
          : op.toolRecovery.state === 'verification_required' ? 'Verify the original outcome before retrying'
          : op.toolRecovery.state === 'retrying' ? 'Retry scheduled' : 'Waiting for the workspace'}</p>}
        <div>Step <code>{op.stepId}</code></div><div>Operation <code>{op.operationId}</code></div>
        {op.resultId && <div>Result <code>{op.resultId}</code></div>}
        {op.attempts.map(a => <div key={a.attemptId}>#{a.number} {a.action} · {a.status} · <code>{a.attemptId}</code>
          {a.usage && <> · {a.usage.input + a.usage.output} tokens</>}</div>)}
      </details>)}
    </>}
  </details>;
}
