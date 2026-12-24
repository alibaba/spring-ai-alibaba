import test from "node:test";
import assert from "node:assert/strict";
import { get } from "node:http";
import { setTimeout as sleep } from "node:timers/promises";
import { pg, suite, until } from "./lab.mjs";
import { DurableRuntime } from "../../../runtime/core/dist/index.js";
import { openDatabase } from "../../../runtime/storage/dist/index.js";

async function metrics(s, url) {
  const response = await fetch(url + "/metrics", {
    headers: { Authorization: "Bearer " + s.tokens.operator },
  });
  assert.equal(response.status, 200);
  return response.json();
}

function connect(s, url, id, cursor, who = "alice", query = "") {
  return new Promise((resolve, reject) => {
    const req = get(
      url + "/v1/session/watch?sessionId=" + id + query,
      {
        headers: {
          Authorization: "Bearer " + s.tokens[who],
          "Last-Event-ID": cursor,
        },
        agent: false,
      },
      resolve,
    );
    req.once("error", reject);
  });
}

async function firstEvent(res) {
  let text = "";
  try {
    for await (const chunk of res) {
      text += chunk.toString();
      const line = text.match(/^data: (.+)\n/m);
      if (line) return JSON.parse(line[1]);
    }
    assert.fail("stream ended before the event");
  } finally {
    res.destroy();
  }
}

test(
  "PostgreSQL replicas multiplex a hot session, recheck membership and resume on another host",
  { timeout: 60000 },
  async (t) => {
    const s = await suite(t, { database: await pg(t) });
    const a = s.server.url,
      b = (await s.node()).url;
    const session = await s.user().createSession();
    const id = session.sessionId;
    await session.share("bob", "viewer");
    const { cursor } = await session.snapshot();
    const count = Number(process.env.AGENTRT_TEST_SUBSCRIBERS ?? 256);
    assert.ok(Number.isInteger(count) && count >= 64);
    const totals = async () => {
      const r = await Promise.all([metrics(s, a), metrics(s, b)]);
      const sum = (k) => r.reduce((n, x) => n + (x.counters[k] ?? 0), 0);
      return [sum("session_readers_total"), sum("session_page_reads_total")];
    };
    const streams = [];
    for (let base = 0; base < count; base += 128) {
      const connections = await Promise.all(
        Array.from({ length: Math.min(128, count - base) }, (_, i) =>
          connect(s, i % 2 ? a : b, id, cursor, i % 4 < 2 ? "alice" : "bob"),
        ),
      );
      streams.push(...connections);
    }
    assert.ok(streams.every((r) => r.statusCode === 200));
    const denied = await connect(s, b, id, cursor, "eve");
    assert.equal(denied.statusCode, 404);
    denied.destroy();
    const [readers, pages] = await totals();
    const start = performance.now();
    const all = Promise.all(
      streams.map(async (r) => ({
        event: await firstEvent(r),
        ms: performance.now() - start,
      })),
    );
    const turn = await session.submit("first");
    const result = await all;
    for (const { event } of result) {
      assert.equal(event.type, "turn.accepted");
      assert.equal(event.turnId, turn.turnId);
      assert.equal(event.cursor, result[0].event.cursor);
    }
    const [requests, reads] = await totals();
    const p95 = result.map((r) => r.ms).sort((x, y) => x - y)[
      Math.floor(count * 0.95)
    ];
    t.diagnostic(
      `${count} clients, ${requests - readers} logical reads, ${reads - pages} page reads, submit to receive p95 ${p95.toFixed(1)} ms`,
    );
    assert.ok(requests - readers >= count);
    assert.ok(reads - pages < count / 4);
    const ack = result[0].event.cursor;
    await session.submit("second");
    const expected = await session.events({ cursor: ack });
    const resumed = await firstEvent(
      await connect(s, b, id, ack, "bob", "&cursor=" + cursor),
    );
    assert.deepEqual(resumed, structuredClone(expected.events[0]));
    const access = await connect(s, b, id, expected.cursor, "bob");
    const revoke = firstEvent(access);
    await session.share("bob", "revoke");
    await session.submit("private");
    assert.equal((await revoke).error.code, "NOT_FOUND");
    const snap = await session.snapshot();
    await s.rpc("operator", "admin", "expire", {
      sessionId: id,
      before: Number(snap.sequence),
    });
    const stream = s
      .user("alice", b)
      .open(id)
      .watch({
        cursor: ack,
        windowSize: 1,
        includeMessages: true,
        signal: AbortSignal.timeout(5000),
      });
    const reset = (await stream.next()).value;
    assert.equal(reset.type, "snapshot");
    assert.equal(reset.snapshot.windowSize, 1);
    assert.equal(reset.snapshot.messages.length, 2);
    const next = stream.next();
    const receipt = await session.submit("after reset");
    assert.equal((await next).value.event.turnId, receipt.turnId);
    await stream.return();

    // Simulate losing the post-commit hint. This writer deliberately has no
    // HTTP host, listeners or NOTIFY publisher attached.
    const writer = new DurableRuntime(await openDatabase(s.db), s.cfg.agents);
    try {
      const checkpoint = await session.snapshot();
      const receiver = await connect(s, b, id, checkpoint.cursor);
      receiver.setTimeout(6000, () =>
        receiver.destroy(Error("missing fallback read")),
      );
      const pending = firstEvent(receiver);
      const missed = await writer.call(
        s.cfg.tokens[s.tokens.alice],
        "session",
        "submit",
        {
          sessionId: id,
          requestId: "silent",
          input: "no notification",
        },
      );
      assert.equal((await pending).turnId, missed.turnId);
    } finally {
      await writer.close();
    }

    // Distinct hot sessions must never share data. Drop one replica with active
    // subscribers and let the SDK rejoin the same address after replacement.
    const sessions = await Promise.all(
      Array.from({ length: 32 }, () => s.user().createSession()),
    );
    const heads = await Promise.all(sessions.map((x) => x.snapshot()));
    const receivers = sessions.map((x, i) =>
      Array.from({ length: 8 }, (_, j) =>
        s
          .user("alice", j % 2 ? a : b)
          .open(x.sessionId)
          .watch({
            cursor: heads[i].cursor,
            signal: AbortSignal.timeout(20000),
          }),
      ),
    );
    const read = Promise.all(
      receivers.map((group) =>
        Promise.all(
          group.map(async (it) => {
            try {
              return (await it.next()).value.event;
            } finally {
              await it.return();
            }
          }),
        ),
      ),
    );
    await until(
      async () =>
        (await metrics(s, a)).subscriptions === 128 &&
        (await metrics(s, b)).subscriptions === 128,
    );
    await s.stop(s.server.proc);
    const sent = await Promise.all(
      sessions.map((x, i) =>
        s
          .user("alice", b)
          .open(x.sessionId)
          .submit("isolated-" + i),
      ),
    );
    await s.node("all", s.server.n);
    const deliveries = await read;
    deliveries.forEach((group, i) =>
      group.forEach((event) => {
        assert.equal(event.turnId, sent[i].turnId);
        assert.equal(event.data.input, "isolated-" + i);
      }),
    );
    await until(
      async () =>
        !(await metrics(s, a)).subscriptions &&
        !(await metrics(s, b)).subscriptions,
    );
    t.diagnostic(
      "32 sessions x 8 subscribers recovered across replica replacement",
    );
  },
);

test(
  "a blocked socket loses no committed events and cannot delay a live reader",
  { timeout: 45000 },
  async (t) => {
    const s = await suite(t);
    const url = s.server.url;
    const session = await s.user().createSession();
    const id = session.sessionId;
    const { cursor } = await session.snapshot();
    for (let i = 0; i < 110; i++) await session.submit("x".repeat(96 * 1024));
    const page = await session.events({ cursor, limit: 100 });
    assert.ok(
      page.events.length > 0 && page.events.length < 10 && page.hasMore,
    );
    const slow = await connect(s, url, id, cursor);
    slow.pause();
    t.after(() => slow.destroy());
    await sleep(200);
    const head = await session.snapshot();
    const fast = firstEvent(await connect(s, url, id, head.cursor));
    const submitted = await session.submit("still live");
    assert.equal((await fast).turnId, submitted.turnId);
    assert.equal((await metrics(s, url)).subscriptions, 1);
    await until(async () => {
      const sample = await metrics(s, url);
      return (
        sample.counters.session_slow_disconnects_total === 1 &&
        sample.subscriptions === 0
      );
    }, 22000);
    const stream = session.watch({
      cursor: page.events[0].cursor,
      signal: AbortSignal.timeout(5000),
      reconnect: false,
    });
    let previous = Number(page.events[0].seq),
      received = 0;
    for await (const { event } of stream) {
      assert.equal(Number(event.seq), ++previous);
      received++;
      if (event.turnId === submitted.turnId) break;
    }
    assert.equal(received, 110);
  },
);
