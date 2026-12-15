import { suite, pg, completed, until } from "../e2e/lab.mjs";
import { writeFileSync } from "node:fs";
import assert from "node:assert/strict";

const count = Number(process.env.SAMPLES || 12);
const hooks = [];
const t = { after: (f) => hooks.push(f) };
const measurements = [];
try {
  const s = await suite(t, { database: await pg(t), split: true });
  s.mock.options.latency = 50;
  s.mock.options.streamDelay = 5;
  let jvm = s.worker("spring", true);
  for (let i = 0; i < count; i++) {
    s.mock.options.hold = true;
    s.mock.options.dropReceipt = true;
    const thread = await s.user().createSession();
    const stop = new AbortController();
    let firstText, firstEvent;
    const itr = thread.watch({
      signal: stop.signal,
      preview: true,
      fromSnapshot: true,
    });
    await itr.next();
    const started = performance.now();
    const watch = (async () => {
      try {
        for await (const u of itr) {
          if (u.type === "committed" && u.event.type === "turn.accepted")
            firstEvent = performance.now() - started;
          if (u.type === "preview" && u.preview.text && !firstText)
            firstText = performance.now() - started;
          if (u.type === "committed" && u.event.type === "turn.succeeded")
            break;
        }
      } catch (e) {
        if (!stop.signal.aborted) throw e;
      }
    })();
    const { turnId } = await thread.submit("Build " + i);
    await until(() => s.mock.jobs.size === i + 1);
    await s.stop(jvm);
    s.mock.options.hold = false;
    await until(
      async () => (await thread.turn(turnId)).tools[0].status === "succeeded",
    );
    jvm = s.worker("spring", true);
    const turn = await completed(thread, turnId);
    assert.equal(turn.status, "succeeded", jvm.logs);
    await Promise.race([
      watch,
      new Promise((done) => setTimeout(done, 800).unref()),
    ]);
    stop.abort();
    await watch;
    const { events } = await thread.events();
    const done = events.find((e) => e.type === "tool.succeeded");
    const resumed = events.findLast((e) => e.type === "turn.claimed");
    const applied = events.find((e) => e.type === "tool.applied");
    const next = events.findLast((e) => e.type === "model.started");
    assert.equal(events.filter((e) => e.type === "tool.applied").length, 1);
    assert.equal(s.mock.prompts.length, 2 * (i + 1));
    assert.equal(
      [...s.mock.attempts.values()].reduce((a, b) => a + b, 0),
      i + 1,
    );
    assert.ok(firstEvent);
    measurements.push({
      firstEvent,
      firstText,
      reclaim: resumed.at - done.at,
      apply: applied.at - done.at,
      next: next.at - done.at,
    });
  }
  const stats = Object.fromEntries(
    Object.keys(measurements[0]).map((k) => {
      const values = measurements
        .map((m) => m[k])
        .filter(Number.isFinite)
        .sort((a, b) => a - b);
      return [
        k,
        {
          count: values.length,
          ms: [50, 95, 99].map((q) =>
            Number(
              values[Math.ceil((q * values.length) / 100) - 1]?.toFixed(2),
            ),
          ),
        },
      ];
    }),
  );
  const results = {
    stats,
    turns: count,
    tools: s.mock.jobs.size,
    modelRequests: s.mock.prompts.length,
  };
  writeFileSync(".artifacts/resume.json", JSON.stringify(results, null, 2));
  console.log(JSON.stringify(results));
} finally {
  for (const f of hooks.reverse()) await f();
}
