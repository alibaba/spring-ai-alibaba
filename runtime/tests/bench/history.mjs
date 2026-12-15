import assert from "node:assert/strict";
import { pg, suite } from "../e2e/lab.mjs";

const count = Number(process.env.HISTORY_COUNT || 1000);
const size = 50,
  concurrency = 8;
const hooks = [];
const test = { after: (fn) => hooks.push(fn) };
const percentile = (times, p = 95) =>
  Number(
    times
      .sort((a, b) => a - b)
      [Math.ceil((p * times.length) / 100) - 1].toFixed(2),
  );
try {
  const s = await suite(test, { database: await pg(test), split: true });
  const session = await s.user().createSession({ agentId: "ts" });
  const submitted = new Set(),
    durations = [];
  let index = 0;
  const begin = performance.now();
  await Promise.all(
    Array.from({ length: concurrency }, async () => {
      while (index < count) {
        const i = index++;
        const start = performance.now();
        const receipt = await session.submit("item-" + i, {
          requestId: "row-" + i,
        });
        durations.push(performance.now() - start);
        submitted.add(receipt.turnId);
      }
    }),
  );
  const seconds = (performance.now() - begin) / 1000;
  assert.equal(submitted.size, count);
  const pages = {};
  for (const op of ["runs", "history"]) {
    let cursor;
    const ids = new Set(),
      times = [];
    do {
      const start = performance.now();
      const page = await session[op]({ cursor, limit: size });
      times.push(performance.now() - start);
      assert.ok(page.items.length <= size);
      for (const row of page.items) {
        assert.ok(submitted.has(row.turnId) && !ids.has(row.turnId));
        ids.add(row.turnId);
      }
      cursor = page.cursor;
    } while (cursor);
    assert.equal(ids.size, count);
    pages[op] = { pages: times.length, p95ms: percentile(times) };
  }
  const claim = async (url) =>
    (
      await s.rpc(
        "typescript",
        "worker",
        "claim",
        { harness: "typescript", stateVersion: "1", waitMs: 12000 },
        url,
      )
    ).work;
  const first = await claim(s.coordinator.url);
  await s.stop(s.coordinator.proc);
  const restart = performance.now();
  const replacement = await s.node("worker");
  const next = await claim(replacement.url);
  assert.equal(next.turnId, first.turnId);
  assert.notEqual(next.runId, first.runId);
  console.log(
    JSON.stringify({
      count,
      concurrency,
      admissionP95ms: percentile(durations),
      perSecond: Number((count / seconds).toFixed(1)),
      pages,
      failoverMs: Math.round(performance.now() - restart),
    }),
  );
} finally {
  for (const fn of hooks.reverse()) await fn();
}
