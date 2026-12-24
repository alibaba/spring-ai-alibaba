import assert from "node:assert/strict";

// Run only with the provisioned local fixture. Never accept a production URL
// or an arbitrary SQL connection from the environment.
export async function managedBaseline({ client, agentId, dc, waitFor }) {
  const sessions = await Promise.all(
    Array.from({ length: 8 }, () => client.createSession({ agentId })),
  );
  const started = performance.now();
  const ids = await Promise.all(
    sessions.flatMap((session) =>
      [0, 1, 2].map(async (n) => {
        const requestId = crypto.randomUUID();
        const submit = () => session.submit("baseline " + n, { requestId });
        const { turnId } = await submit();
        assert.equal((await submit()).turnId, turnId);
        await waitFor(turnId, "SUCCEEDED", session);
        assert.match(turnId, /^[a-f0-9]{64}$/);
        return turnId;
      }),
    ),
  );
  const elapsed = (performance.now() - started) / 1000;
  assert.equal(new Set(ids).size, ids.length);
  for (const session of sessions) {
    const snapshot = await session.snapshot();
    assert.equal(snapshot.turns.length, 3);
    assert.equal(snapshot.tools.length, 0);
  }
  const rows = dc(
    "exec",
    "-T",
    "db",
    "psql",
    "-U",
    "managed_agents",
    "-d",
    "managed_agents",
    "-At",
    "-c",
    "WITH events AS (SELECT tenant,sid,turn_id,payload::jsonb->>'type' kind,(payload::jsonb->>'at')::bigint ts FROM agentrt_events WHERE turn_id in (" +
      ids.map((id) => "'" + id + "'").join(",") +
      ")), stats AS (" +
      "SELECT tenant,sid,turn_id,min(ts) filter(where kind='turn.accepted') a,min(ts) filter(where kind='turn.claimed') b,max(ts) filter(where kind='turn.succeeded') c " +
      "FROM events GROUP BY tenant,sid,turn_id) SELECT payload::jsonb->'metadata'->>'instanceId',b-a,c-a " +
      "FROM stats JOIN agentrt_steps USING (tenant,sid,turn_id) WHERE kind='claim'",
  ).split("\n");
  assert.equal(rows.length, ids.length);
  const counts = new Map(),
    queue = [],
    total = [];
  for (const row of rows) {
    const [node, wait, time] = row.split("|");
    assert.ok(node && wait && time, "incomplete execution audit row");
    counts.set(node, (counts.get(node) ?? 0) + 1);
    queue.push(Number(wait));
    total.push(Number(time));
  }
  assert.equal(counts.size, 2, "both managed Pi processes should handle work");
  const p95 = (values) =>
    values.sort((a, b) => a - b)[Math.ceil(values.length * 0.95) - 1];
  console.log(
    "Managed Pi local fixture",
    JSON.stringify({
      sessions: sessions.length,
      turns: ids.length,
      duplicates: 0,
      claimsPerReplica: [...counts.values()],
      turnsPerSecond: +(ids.length / elapsed).toFixed(2),
      p95QueueMs: p95(queue),
      p95TurnMs: p95(total),
    }),
  );
}
