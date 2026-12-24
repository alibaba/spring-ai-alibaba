// Native stack with local identities and a loopback only channel.
import { localDM } from "./personal-sharing.mjs";
import { execFile, execFileSync } from "node:child_process";
import { promisify } from "node:util";
import assert from "node:assert/strict";
import { writeFileSync } from "node:fs";
import {
  ManagedAgentClient,
  ManagedChannel,
} from "../../sdk/agent/typescript/dist/index.js";
export async function delivery({
  c,
  admin,
  cli,
  page,
  expect,
  url,
  env,
  launcher,
  home,
  user,
}) {
  const cleanup = [];
  const member = async () => {
    const name = "member-" + crypto.randomUUID().slice(0, 8),
      password = crypto.randomUUID();
    const { user: record } = await admin.call("/api/admin/users", {
      username: name,
      initialPassword: password,
    });
    cleanup.push(record);
    const { token } = await ManagedAgentClient.login(url, name, password);
    return {
      name,
      password,
      id: record.userId,
      client: await ManagedAgentClient.connect(url, token),
    };
  };
  const rejected = (e) => [401, 403, 404].includes(e.status);
  const poll = (fn) =>
    expect.poll(fn, { timeout: 40000, intervals: [250, 500, 1000] });
  try {
    const { agent, definition } = cli(
      "init",
      "Team assistant",
      "--model",
      "fixture",
    );
    await c
      .memory(definition.defaultMemoryStoreIds[0])
      .put("profile.md", "personal-blue-marker", 0);
    function publish(extra = {}) {
      writeFileSync(
        home + "/team.json",
        JSON.stringify({
          ...extra,
          instructions: "Delegate research and review to separate workers.",
          reviewSeconds: 3,
          knowledge: "team-blue",
          roles: {
            research: { instructions: "Read the shared knowledge." },
            review: {
              instructions: "Propose a release issue.",
              createIssue: true,
            },
          },
        }),
      );
      cli("workspace", "write", "team.json", home + "/team.json");
      cli("workspace", "apply");
    }
    publish();
    const { sessionId: sid } = cli("new", "Release team", "--team");
    const s = c.open(sid);
    console.log("team", sid);
    assert.equal((await s.view()).teamwork, true);
    const a = await member();
    await s.invite(a.name, "contributor");
    const writer = a.client.open(sid);
    const binding = await writer.connectChannel("chat", "personal-inbox");
    const bot = new ManagedChannel(binding);
    const other = new ManagedChannel(
      await writer.connectChannel("chat", "other-device"),
    );
    const send = () =>
      bot.receive("personal-inbox", "external-1", "team-agent-probe");
    const { turnId } = await send();
    assert.equal((await send()).turnId, turnId);
    const claim = () => bot.session.claimDelivery(turnId);
    assert.equal((await claim()).state, "WAITING");
    await assert.rejects(other.session.claimDelivery(turnId), rejected);
    const feed = () => c.unifiedInbox({ filter: "pending" });
    await poll(
      async () =>
        (await feed()).items.filter(
          (n) => n.rootRunId === turnId && n.interactionId,
        ).length,
    ).toBe(1);
    const notice = (await feed()).items.find((n) => n.interactionId);
    assert.equal(notice.canRespond, true);
    assert.equal(notice.unread, true);
    assert.ok(Array.isArray(cli("inbox", "--pending").business.items));
    assert.equal(cli("recent", "--unread").items[0].sessionId, sid);
    assert.equal(
      (await admin.inboxPage()).items.some((i) => i.sessionId === sid),
      false,
    );
    const button = (name) => page.getByRole("button", { name, exact: true });
    await page.reload();
    await button("任务中心").click();
    await page.getByText("待办", { exact: true }).first().click();
    await page
      .locator("button.task-link")
      .filter({ hasText: "review" })
      .first()
      .click();
    await expect(
      page.getByText("team_create_issue", { exact: true }),
    ).toBeVisible();
    await button("同意子任务").click();
    await poll(async () => (await s.run(turnId)).status).toBe("SUCCEEDED");
    const audit = await s.teamAudit();
    assert.equal(audit.length, 1);
    assert.ok(audit[0].issueId);
    assert.equal(audit[0].approver, user.userId);
    await poll(async () =>
      (await c.inboxPage({ filter: "notifications" })).items.some(
        (x) => x.issueId === audit[0].issueId,
      ),
    ).toBe(true);
    await poll(async () => (await feed()).items.length).toBe(0);
    let id;
    const failure = await bot.deliver(turnId, async (message) => {
      id = message.id;
      assert.ok(message.link.includes(sid));
      assert.doesNotMatch(
        message.summary,
        /team-blue|marker|Team knowledge|issue|personal-inbox/,
      );
      return { failed: true };
    });
    assert.equal(failure.state, "RETRY");
    await new Promise((res) => setTimeout(res, 1150));
    const restarted = new ManagedChannel(binding);
    const [one, two] = await Promise.all([
      restarted.session.claimDelivery(turnId),
      claim(),
    ]);
    const leased = one.lease ? one : two;
    assert.ok(leased.lease);
    assert.equal([one, two].filter((x) => x.lease).length, 1);
    assert.equal(leased.id, id);
    const ack = () =>
      restarted.session.ackDelivery(turnId, leased.lease, {
        receipt: "remote-message-1",
      });
    assert.equal((await ack()).state, "DELIVERED");
    assert.equal((await ack()).state, "DELIVERED");
    assert.equal((await claim()).lease, undefined);
    const delivered = cli("deliveries", "--session", sid).items[0];
    assert.equal(delivered.attempts, 2);
    assert.equal(delivered.receipt, "remote-message-1");
    assert.equal(delivered.lease, undefined);
    await page.getByText("投递记录", { exact: true }).first().click();
    await expect(page.getByText(/回执 remote-message-1/)).toBeVisible();
    assert.equal((await s.teamAudit()).length, 1);
    assert.equal((await send()).turnId, turnId);
    console.log(
      "One channel Turn, web approval, one issue, 2 attempts, 1 confirmed receipt",
    );
    const rpc = execFileSync(launcher, ["acp"], {
      env: { ...env, AGENTRT_AGENT: agent.id },
      encoding: "utf8",
      timeout: 20000,
      input: [
        { id: 1, method: "initialize", params: { protocolVersion: 1 } },
        {
          id: 2,
          method: "_managed/recent",
          params: { q: "Release team", limit: 2 },
        },
        {
          id: 3,
          method: "_managed/unifiedInbox",
          params: { filter: "notifications" },
        },
      ]
        .map((m) => JSON.stringify({ jsonrpc: "2.0", ...m }) + "\n")
        .join(""),
    })
      .trim()
      .split("\n")
      .map((line) => JSON.parse(line));
    assert.equal(rpc.find((m) => m.id === 2).result.items[0].sessionId, sid);
    assert.ok(
      rpc.find((m) => m.id === 3).result.items.some((i) => i.deliveryId === id),
    );
    await a.client.inboxPage({ notifications: false });
    const quiet = await bot.receive("personal-inbox", "mute", "hello");
    await poll(async () => (await s.run(quiet.turnId)).status).toBe(
      "SUCCEEDED",
    );
    const muted = await bot.session.claimDelivery(quiet.turnId);
    assert.equal(muted.state, "SUPPRESSED");
    assert.equal(muted.lease, undefined);
    await a.client.inboxPage({ notifications: true });
    const turn2 = (await bot.receive("personal-inbox", "external-2", "hello"))
      .turnId;
    await poll(async () => (await s.run(turn2)).status).toBe("SUCCEEDED");
    const unknown = await bot.deliver(turn2, async () => ({ uncertain: true }));
    assert.equal(unknown.state, "UNCERTAIN");
    await assert.rejects(writer.retryDelivery(unknown), rejected);
    assert.equal((await s.retryDelivery(unknown)).state, "RETRY");
    await s.revoke(a.id);
    await assert.rejects(bot.session.claimDelivery(turn2), rejected);
    await assert.rejects(writer.view(), rejected);
    assert.ok(
      !(await a.client.recent()).items.some((x) => x.sessionId === sid),
    );
    assert.ok(
      !(await a.client.inboxPage()).items.some((x) => x.sessionId === sid),
    );
    console.log(
      "Revocation prevents delivery, deep link access and indexed access",
    );
    const privateSession = await c.createSession({
      agentId: agent.id,
      title: "Private direct messages",
    });
    const dm = localDM(launcher, privateSession.sessionId);
    const me = { id: user.userId };
    dm(a, "submit", { input: "denied" }, undefined, 403);
    const concurrency = Number(process.env.AGENTRT_TEST_SUBSCRIBERS || 4);
    const streams = Array.from({ length: concurrency }, async () => {
      const seen = new Set();
      let first;
      for await (const update of privateSession.watch({
        signal: AbortSignal.timeout(40000),
      })) {
        if (update.type !== "committed") continue;
        const e = update.event;
        assert.equal(seen.has(e.eventId), false);
        seen.add(e.eventId);
        if (e.turnId && !first) first = performance.now();
        if (e.type === "run.succeeded")
          return {
            turn: e.turnId,
            events: seen.size,
            first,
            finished: performance.now(),
          };
      }
      throw Error("No terminal event");
    });
    const readers = Promise.all(streams);
    const before = performance.now();
    const privateInput = { input: "hello" };
    const admission = dm(me, "submit", privateInput, "channel:original");
    const accepted = performance.now();
    const reports = await readers;
    assert.equal(
      dm(me, "submit", privateInput, "channel:original").runId,
      admission.runId,
    );
    assert.ok(
      reports.every(
        (r) => r.turn === admission.runId && r.events === reports[0].events,
      ),
    );
    const start = performance.now();
    const histories = await Promise.all(
      Array.from({ length: concurrency }, () =>
        privateSession.listRuns(undefined, 10),
      ),
    );
    assert.ok(
      histories.every((h) => JSON.stringify(h).includes(admission.runId)),
    );
    const elapsed = Math.round(performance.now() - start);
    const ref = { runId: admission.runId };
    const grant = dm(me, "claimDelivery", ref);
    assert.ok(grant.lease);
    assert.equal(
      dm(me, "ackDelivery", {
        ...ref,
        lease: grant.lease,
        receipt: "direct-receipt",
      }).state,
      "DELIVERED",
    );
    assert.equal(
      (await privateSession.deliveries()).items[0].receipt,
      "direct-receipt",
    );
    console.log(
      "Private DM: subscribers",
      concurrency,
      "events each",
      reports[0].events,
      "admission including docker bridge ms",
      Math.round(accepted - before),
      "concurrent history batch ms",
      elapsed,
    );
    if (process.env.AGENTRT_TEST_DM_LIVE === "1") {
      assert.ok(
        process.env.CONTROL_PLANE_TEST_POSTGRES_DSN,
        "Provide a disposable test Postgres",
      );
      const live = cli("new", "Feishu delivery", "--team");
      const session = c.open(live.sessionId);
      const go = promisify(execFile)(
        "go",
        [
          "test",
          "./internal/product",
          "-run",
          "^TestDurableDirectDelivery$",
          "-count=1",
          "-timeout",
          "90s",
        ],
        {
          cwd: "cloud-agents/control-plane",
          env: {
            ...process.env,
            AGENTRT_TEST_DM_SESSION: live.sessionId,
            AGENTRT_TEST_DM_USER: user.userId,
            GIN_MODE: "release",
          },
        },
      );
      await Promise.race([
        go.then(() => {
          throw Error("premature channel completion");
        }),
        poll(async () => (await session.taskTree()).pending).toBe(1),
      ]);
      const task = (await session.taskTree()).tasks.find(
        (t) => t.pending.length,
      );
      await session.respondTask(task, task.pending[0].id, true);
      const out = await go;
      assert.doesNotMatch(out.stdout, /no tests to run|SKIP/);
      const results = (await session.deliveries()).items;
      assert.equal(results.length, 1);
      assert.equal(results[0].receipt, "remote-42");
      assert.equal(results[0].attempts, 2);
      assert.equal((await session.teamAudit()).length, 1);
      console.log(
        "Postgres scheduler → native Java → approval → Feishu HTTP fixture → durable receipt",
      );
    }
    const count = Number(process.env.AGENTRT_TEST_SESSIONS || 64);
    for (let i = 0; i < count; i += 4)
      await Promise.all(
        Array.from({ length: Math.min(4, count - i) }, (_, j) =>
          c.createSession({ agentId: agent.id, title: "history-" + (i + j) }),
        ),
      );
    const ids = new Set();
    let after;
    do {
      const page = await c.recent({ limit: 13, q: "history-", after });
      for (const x of page.items) {
        assert.equal(ids.has(x.sessionId), false);
        ids.add(x.sessionId);
        assert.equal(x.agentId, agent.id);
      }
      after = page.nextCursor;
    } while (after);
    assert.equal(ids.size, count);
    const samples = [];
    const originalFetch = globalThis.fetch;
    let requests = 0;
    try {
      globalThis.fetch = (...args) => {
        requests++;
        return originalFetch(...args);
      };
      for (let i = 0; i < 12; i++) {
        const start = performance.now();
        const rows = await c.recent({ limit: 20 });
        assert.equal(rows.items.length, 20);
        samples.push(Math.round(performance.now() - start));
      }
    } finally {
      globalThis.fetch = originalFetch;
    }
    assert.equal(requests, samples.length);
    samples.sort((a, b) => a - b);
    let match = cli("recent", "--search", "Release team");
    while (!match.items.length && match.nextCursor)
      match = cli(
        "recent",
        "--search",
        "Release team",
        "--after",
        match.nextCursor,
      );
    assert.equal(match.items[0].sessionId, sid);
    console.log(
      "Recent sessions",
      count,
      "historical, 20 per page;",
      requests,
      "requests;",
      samples.length,
      "samples (ms)",
      samples,
    );
  } finally {
    for (const account of cleanup)
      await admin.call(
        "/api/admin/users/" + account.userId,
        { version: account.version },
        undefined,
        undefined,
        "DELETE",
      );
  }
}
