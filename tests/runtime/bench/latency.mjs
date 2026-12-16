import { pg, suite, until } from "../e2e/lab.mjs";
import { promisify } from "node:util";
import { execFile } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";
import { writeFileSync, mkdirSync } from "node:fs";
import assert from "node:assert/strict";

const N = Number(process.env.SAMPLES || 32);
const percentile = (data) => {
  const sorted = [...data].sort((a, b) => a - b);
  return Object.fromEntries(
    [50, 95, 99].map((p) => [
      "p" + p,
      +sorted[Math.ceil((data.length * p) / 100) - 1].toFixed(2),
    ]),
  );
};
const report = {
  samples: N,
  warmups: 3,
  unit: "ms",
  model: "local fixed reply, no tools, non-streaming",
  node: process.version,
};
mkdirSync(".artifacts", { recursive: true });
for (const name of ["sqlite", "postgres"]) {
  const cleanup = [];
  const t = { after: (fn) => cleanup.push(fn) };
  try {
    const database = name === "sqlite" ? undefined : await pg(t);
    const s = await suite(t, {
      database,
      split: name === "postgres",
      connectors: false,
    });
    s.mock.options.calls = [];
    if (!database) {
      const run = await promisify(execFile)("java", [
        "-cp",
        "workers/agent/spring-ai/target/spring-ai-worker-0.1.0.jar",
        "tests/runtime/bench/SpringBaseline.java",
        s.mock.url,
        String(N),
      ]);
      report.nativeSpring = percentile(
        JSON.parse(run.stdout.trim().split("\n").at(-1)).map((n) => n / 1000),
      );
    }
    const admission = [],
      firstEvent = [],
      completed = [],
      modelStart = [],
      rows = [];
    s.worker();
    const base = s.mock.prompts.length;
    for (let i = 0; i < N + 3; i++) {
      const session = await s.user().createSession();
      const started = performance.now();
      const { turnId } = await session.submit("ping");
      const accepted = performance.now();
      const history = await session.events();
      assert.equal(history.events.at(1).type, "turn.accepted");
      const first = performance.now();
      const end = Date.now() + 12000;
      while ((await session.turn(turnId)).status !== "succeeded") {
        if (Date.now() > end) throw Error("timeout");
        await sleep(12);
      }
      const finished = performance.now();
      const { events } = await session.events();
      const steps = (await session.graph(turnId)).steps;
      if (i >= 3) {
        admission.push(accepted - started);
        firstEvent.push(first - started);
        completed.push(finished - started);
        modelStart.push(
          events.find((e) => e.type === "model.started").at - events[1].at,
        );
        rows.push({
          publicEvents: events.length - 1,
          privateSteps: steps.length,
        });
      }
    }
    const requests = s.mock.prompts.length - base;
    assert.equal(requests, N + 3);
    report[name] = {
      admission: percentile(admission),
      firstHistoryRead: percentile(firstEvent),
      modelReadyAfterAdmission: percentile(modelStart),
      resultObserved: percentile(completed),
      modelRequests: requests - 3,
      extraModelRequests: requests - N - 3,
      records: rows[0],
    };
  } finally {
    for (const fn of cleanup.reverse()) await fn();
  }
}
writeFileSync(".artifacts/bench.json", JSON.stringify(report, null, 2));
console.log(report);
