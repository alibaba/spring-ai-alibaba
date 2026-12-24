// Copyright 2024-2026 the original author or authors. Apache-2.0.
import assert from "node:assert/strict";
import { ManagedAgentClient } from "../../sdk/agent/typescript/dist/index.js";
import { createInterface } from "node:readline";
import { execFileSync, spawn } from "node:child_process";
import { resolve } from "node:path";
import { readFileSync, writeFileSync } from "node:fs";

export async function team({
  token,
  c,
  admin,
  cli,
  page,
  browser,
  expect,
  env,
  url,
  launcher,
  home,
  logs,
}) {
  const cleanup = [];
  const faults = process.env.AGENTRT_TEST_TEAM_FAULTS === "1";
  if (process.env.AGENTRT_TEST_BUNDLE)
    assert.ok(!faults && process.env.AGENTRT_TEST_RESTART !== "1");
  const compose = (...args) =>
    execFileSync(
      "docker",
      [
        "compose",
        "-p",
        process.env.COMPOSE_PROJECT_NAME || "agentrt-independent",
        "--env-file",
        "local/.env",
        "--env-file",
        "local/.env.runtime",
        "-f",
        "compose.yaml",
        "-f",
        "local/compose.yaml",
        "-f",
        "runtime.yaml",
        "-f",
        resolve("tests/e2e/team-faults.yaml"),
        ...args,
      ],
      {
        env: {
          ...process.env,
          TEAM_RELAY: resolve("tests/e2e/team-faults.py"),
        },
        cwd: "cloud-agents/deploy",
        encoding: "utf8",
        timeout: 155000,
        stdio: ["ignore", "pipe", "pipe"],
      },
    );
  const relaunch = [
    "up",
    "-d",
    "--no-deps",
    "--force-recreate",
    "--wait",
    "-t",
    "3",
  ];
  let changed = false;
  const user = async () => {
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
    const a = await user(),
      d = await user();
    await s.invite(a.name, "viewer");
    await s.invite(d.name, "approver");
    const viewer = a.client.open(sid),
      reviewer = d.client.open(sid);
    await assert.rejects(viewer.teamAudit(), rejected);
    const restart = faults || process.env.AGENTRT_TEST_RESTART === "1";
    if (faults) {
      changed = true;
      compose(...relaunch, "team-faults");
    }
    const { turnId } = cli("send", "team-agent-probe", "--session", sid);
    const tree = () => s.taskTree(turnId);
    console.log("turn", turnId);
    // The approval can arrive before the sibling starts. Restart only once both are visible.
    await poll(async () => {
      const t = await tree();
      if (
        t.tasks.some(
          (x) => !x.parentId && ["FAILED", "SUCCEEDED"].includes(x.status),
        )
      )
        throw Error(JSON.stringify(t));
      return (
        t.pending === 1 &&
        t.tasks.some((x) => x.worker === "research" && x.status === "RUNNING")
      );
    }).toBe(true);
    const r = (await tree()).tasks.find((t) => t.worker === "review");
    const interaction = r.pending[0].id;
    console.log("pending", r.sessionId, interaction);
    const visiblePending = async (participant) =>
      (await participant.taskTree(turnId)).tasks.find((task) => task.sessionId === r.sessionId).pending[0];
    const restricted = await visiblePending(viewer);
    assert.equal(restricted.id, interaction);
    assert.equal(restricted.canRespond, false);
    assert.equal(restricted.call.arguments, undefined);
    assert.ok((await visiblePending(reviewer)).call.arguments);
    await assert.rejects(viewer.respondTask(r, interaction, true), rejected);
    if (restart) {
      // Count the in-flight model attempt before replacing the process that owns it.
      await poll(async () => (await s.usage(turnId)).modelCalls).toBe(3);
      if (faults) {
        compose(...relaunch, "agent-service", "tool-worker");
      } else
        execFileSync(launcher, [...relaunch, "agent-service"], {
          stdio: "pipe",
          timeout: 150000,
        });
      await poll(async () => {
        try {
          return (await reviewer.taskTree(turnId)).pending;
        } catch (e) {
          if (
            [502, 503, 504].includes(e.status) ||
            ["ECONNRESET", "ECONNREFUSED", "UND_ERR_SOCKET"].includes(
              e.cause?.code,
            )
          )
            return -1;
          throw e;
        }
      }).toBe(1);
      console.log("Same pending approval after replacement");
    }
    const p = await browser.newPage({ viewport: { width: 1140, height: 830 } });
    p.setDefaultTimeout(12000);
    await p.goto(url + "/personal.html?session=" + sid);
    await p.getByLabel("账号", { exact: true }).fill(d.name);
    await p.getByLabel("密码", { exact: true }).fill(d.password);
    const click = (name) =>
      p.getByRole("button", { name, exact: true }).click();
    await click("登录");
    await click("任务中心");
    await p.getByText("任务树", { exact: true }).first().click();
    await expect(
      p.getByText("team_create_issue", { exact: true }),
    ).toBeVisible();
    await click("同意子任务");
    await p.getByText("已同意", { exact: true }).waitFor();
    await p.close();
    await poll(async () => (await s.run(turnId)).status).toBe("SUCCEEDED");
    const done = await viewer.taskTree(turnId);
    const audit = cli("team-audit", "--session", sid);
    console.log("evidence", audit[0].state, audit[0].budget);
    assert.match(JSON.stringify(done), /Team knowledge verified/);
    assert.ok(JSON.stringify(done).includes(audit[0].issueId));
    assert.equal(done.succeeded, 2);
    assert.equal(audit.length, 1);
    assert.equal(audit[0].state, "CONFIRMED");
    assert.equal(audit[0].approver, d.id);
    console.log("Team receipt", audit[0].issueId);
    const issue = await c.call(
      "/api/v1/issues/" +
        audit[0].issueId +
        "?tenant=" +
        c.space.tenant +
        "&namespace=" +
        c.space.name,
    );
    assert.equal(issue.issue.title, "Release review");
    assert.equal(issue.issue.sourceRef, sid + "/" + audit[0].executionId);
    // Budget counts request/prepared. Only the interrupted research step is retried.
    const expectedModelCalls = restart ? 6 : 5;
    assert.equal((await s.usage(turnId)).modelCalls, expectedModelCalls);
    assert.equal(audit[0].budget.used, expectedModelCalls);
    const completed = (await a.client.inbox()).items.filter(
      (n) => n.runId === turnId && n.status === "SUCCEEDED",
    );
    assert.equal(completed.length, 1);
    const java =
      process.env.AGENTRT_TEST_JAVA_CP ||
      "sdk/agent/java/target/classes:" +
        readFileSync(logs + "/managed-classpath.txt", "utf8").trim();
    execFileSync(
      "java",
      [
        "-cp",
        java,
        "tests/e2e/ManagedTeamProbe.java",
        sid,
        turnId,
        audit[0].issueId,
      ],
      {
        env: {
          ...env,
          JAVA_HOME: process.env.JAVA_HOME,
          AGENTRT_TOKEN: token,
          AGENTRT_NAMESPACE: c.space.name,
          AGENTRT_TENANT: c.space.tenant,
        },
        timeout: 30000,
      },
    );
    const editor = spawn(launcher, ["acp"], {
      env: { ...env, AGENTRT_AGENT: agent.id },
      timeout: 23000,
      stdio: ["pipe", "pipe", "inherit"],
    });
    try {
      const it = createInterface({ input: editor.stdout })[
        Symbol.asyncIterator
      ]();
      async function rpc(id, method, params) {
        editor.stdin.write(
          JSON.stringify({ jsonrpc: "2.0", id, method, params }) + "\n",
        );
        while (true) {
          const { value, done } = await it.next();
          assert.ok(!done, "ACP terminated early");
          const message = JSON.parse(value);
          if (message.id !== id) continue;
          assert.ifError(message.error);
          return message.result;
        }
      }
      await rpc(1, "initialize", { protocolVersion: 1 });
      await rpc(2, "session/load", { sessionId: sid });
      const [report] = await rpc(3, "_managed/teamAudit", { sessionId: sid });
      assert.equal(report.issueId, audit[0].issueId);
    } finally {
      editor.stdin.end();
      editor.kill();
    }
    console.log("Java and ACP verified shared evidence");
    const next = await s.submit("team-branch-probe");
    const second = () => s.taskTree(next.turnId);
    await poll(async () => (await second()).pending).toBe(1);
    const review = (await second()).tasks.find((x) => x.worker === "review");
    const approve = () =>
      reviewer.respondTask(review, review.pending[0].id, true);
    const results = await Promise.allSettled([approve(), approve()]);
    assert.equal(results.filter((x) => x.status === "fulfilled").length, 1);
    const status = async () =>
      (await s.teamAudit()).find((d) => d.rootRunId === next.turnId);
    await s.revoke(d.id);
    await poll(async () => (await status()).state).toBe("REAUTH_REQUIRED");
    const waiting = await status();
    assert.ok(!waiting.issueId);
    await assert.rejects(reviewer.teamAudit(), rejected);
    console.log("Revoked after approval; no dispatch", waiting.executionId);
    await s.reauthorizeTask(waiting);
    await assert.rejects(s.reauthorizeTask(waiting));
    if (faults) {
      await poll(async () => (await status()).state).toBe("NOT_FOUND");
      const unresolved = await status();
      console.log("Missing result is not replayed", unresolved.executionId);
      await s.reconcileTask(unresolved);
      assert.equal((await status()).state, "NOT_FOUND");
      await s.reauthorizeTask(unresolved);
    }
    await poll(async () => (await s.run(next.turnId)).status).toBe("SUCCEEDED");
    const confirmed = await status();
    assert.equal(confirmed.state, "CONFIRMED");
    assert.equal(confirmed.executionId, waiting.executionId);
    assert.equal(confirmed.history[0].approver, d.id);
    assert.equal(confirmed.approver, audit[0].initiator);
    const failed = (await second()).tasks.find((t) => t.worker === "research");
    assert.equal(failed.status, "FAILED");
    await assert.rejects(s.retryTask(review));
    const receipt = await s.retryTask(failed);
    await poll(async () => (await second()).succeeded).toBe(2);
    assert.deepEqual(await s.retryTask(failed), receipt);
    const after = await second();
    assert.equal(after.tasks.length, 4);
    assert.equal(after.tasks.filter((t) => t.worker === "review").length, 1);
    assert.match(JSON.stringify(after), /Research retry verified/);
    assert.equal((await status()).issueId, confirmed.issueId);
    console.log(
      "Failed read retried exactly once; successful sibling preserved",
      confirmed.issueId,
    );
    if (faults) {
      const relay = compose("logs", "--no-color", "team-faults");
      assert.match(relay, /dropped 202/);
      assert.deepEqual(
        [...relay.matchAll(/attempt [0-9]+ (exec_\w+)/g)].map((m) => m[1]),
        [audit[0].executionId, waiting.executionId, waiting.executionId],
      );
      console.log(
        "Agent replacement and lost acknowledgement confirmed with provider evidence",
      );
    }
    if (
      process.env.AGENTRT_TEST_APPROVAL_EXPIRY === "1" &&
      !process.env.AGENTRT_TEST_BUNDLE &&
      !faults
    ) {
      publish({ approvalSeconds: 7 });
      const expiry = c.open(
        cli("new", "Team approval lifetime", "--team").sessionId,
      );
      const turn = await expiry.submit("team-agent-probe");
      await poll(async () => (await expiry.taskTree(turn.turnId)).pending).toBe(
        1,
      );
      const held = (await expiry.taskTree(turn.turnId)).tasks.find(
        (t) => t.worker === "review",
      );
      const read = async () => (await expiry.teamAudit())[0];
      await expiry.invite(d.name, "approver");
      const prior = d.client.open(expiry.sessionId);
      execFileSync(launcher, ["pause", "tool-worker"], {
        stdio: "pipe",
        timeout: 15000,
      });
      try {
        await prior.respondTask(held, held.pending[0].id, true);
        const first = await read();
        assert.equal(first.state, "APPROVED");
        await new Promise((ok) =>
          setTimeout(ok, Math.max(first.expiresAt - Date.now(), 0) + 1000),
        );
      } finally {
        execFileSync(launcher, ["unpause", "tool-worker"], {
          stdio: "pipe",
          timeout: 15000,
        });
      }
      await poll(async () => (await read()).state).toBe("REAUTH_REQUIRED");
      const stale = await read();
      const approvals = await Promise.allSettled([
        prior.reauthorizeTask(stale),
        expiry.reauthorizeTask(stale),
      ]);
      assert.equal(approvals.filter((x) => x.status === "fulfilled").length, 1);
      await poll(async () => (await expiry.run(turn.turnId)).status).toBe(
        "SUCCEEDED",
      );
      assert.equal((await read()).revision, 2);
      assert.equal((await read()).executionId, stale.executionId);
      await assert.rejects(prior.reauthorizeTask(stale));
      await assert.rejects(prior.respondTask(held, held.pending[0].id, true));
      assert.equal((await read()).state, "CONFIRMED");
      console.log(
        "Expired approval replaced once under contention, stale responses rejected",
      );
    }
    if (!faults) {
      publish({ timeoutSeconds: 7 });
      const timed = c.open(
        cli("new", "Team with deadline", "--team").sessionId,
      );
      const limited = await timed.submit("team-agent-probe");
      await poll(
        async () => (await timed.taskTree(limited.turnId)).pending,
      ).toBe(1);
      await poll(async () => (await timed.run(limited.turnId)).status).toBe(
        "CANCELLED",
      );
      await poll(
        async () => (await timed.taskTree(limited.turnId)).pending,
      ).toBe(0);
      assert.equal((await timed.teamAudit()).length, 0);
      console.log("Deadline stopped pending review without a write");
      for (const options of [{ maxParallel: 1 }, { maxModelCalls: 1 }]) {
        publish({ ...options, timeoutSeconds: 15 });
        const constrained = c.open(
          cli("new", "Team limits", "--team").sessionId,
        );
        const turn = await constrained.submit("team-agent-probe");
        await poll(async () =>
          ["FAILED", "CANCELLED", "SUCCEEDED"].includes(
            (await constrained.run(turn.turnId)).status,
          ),
        ).toBe(true);
        const tree = await constrained.taskTree(turn.turnId);
        const state = tree.tasks[0].status;
        console.log(
          "Limited team",
          options,
          state,
          tree.tasks.map((t) => t.status),
        );
        assert.equal((await constrained.teamAudit()).length, 0);
        if (options.maxParallel) assert.equal(tree.tasks.length, 1);
        else assert.equal(tree.succeeded, 0);
      }
    }
  } finally {
    if (changed) {
      execFileSync(launcher, [...relaunch, "agent-service", "tool-worker"], {
        stdio: "pipe",
        timeout: 150000,
      });
      compose("logs", "--no-color", "team-faults")
        .split("\n")
        .filter((s) => s.includes("attempt") || s.includes("dropped"))
        .forEach((s) => console.log(s));
      compose("rm", "-s", "-f", "team-faults");
      await poll(async () => {
        try {
          await c.agents();
          return true;
        } catch {
          return false;
        }
      }).toBe(true);
    }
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
