import assert from "node:assert/strict";

// Exercise the admission boundary while an existing Pi Turn is waiting on
// approval. Switch only the agent-service in this test's Compose project.
export async function verifyDrain({ client, agentId, env, dc, waitFor }) {
  const session = await client.createSession({ agentId });
  const requestId = crypto.randomUUID();
  const submit = () => session.submit("durable-probe", { requestId });
  const { turnId } = await submit();
  await waitFor(turnId, "WAITING", session);
  const approval = (await session.snapshot()).interactions.find(
    (x) => x.turnId === turnId,
  );
  assert.equal(approval.name, "execute");
  const switchMode = (mode) => {
    env.MANAGED_AGENTS_RUNTIME_ADMISSION = mode;
    dc(
      "up",
      "-d",
      "--no-deps",
      "--force-recreate",
      "--wait",
      "--wait-timeout",
      "150",
      "agent-service",
    );
  };
  try {
    switchMode("drain");
    await assert.rejects(
      client.createSession({ agentId }),
      (e) => e.status === 503,
    );
    await assert.rejects(
      session.submit("held until upgrade"),
      (e) => e.status === 503,
    );
    assert.equal((await submit()).turnId, turnId);
    await session.approve(turnId, approval.interactionId, true);
    await waitFor(turnId, "SUCCEEDED", session);
    const snapshot = await session.snapshot();
    assert.equal(snapshot.turns.length, 1);
    assert.equal(snapshot.tools.length, 1);
    assert.equal(snapshot.tools[0].status, "succeeded");
  } finally {
    switchMode("active");
  }
  assert.equal((await submit()).turnId, turnId);
  const next = await session.submit("local-probe");
  await waitFor(next.turnId, "SUCCEEDED", session);
  assert.notEqual(next.turnId, turnId);
  console.log(
    "Admission drain and rollback verified: new work held, previous receipt replayed, original tool completed once",
  );
}
