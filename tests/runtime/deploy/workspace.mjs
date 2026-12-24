import test from "node:test";
import assert from "node:assert/strict";
import {
  mkdirSync,
  readFileSync,
  existsSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { parseEnv } from "node:util";
import { once } from "node:events";
import { execFileSync } from "node:child_process";
import { lab, port, until, address, completed } from "../e2e/lab.mjs";
import { fixture } from "../e2e/fixture.mjs";
import { AgentClient } from "../../../sdk/agent/runtime-ts/dist/index.js";
import { codingTools } from "../../../harnesses/workspace/dist/index.js";

const cli = "clients/cli/dist/index.js";
test(
  "Pi coding workspace, cross-device approvals, permissions and durable resume",
  { timeout: 55000 },
  async (t) => {
    const l = lab(t),
      api = await port(),
      model = await fixture(),
      root = l.dir + "/project";
    t.after(() => {
      model.server.close();
      model.server.closeAllConnections();
    });
    mkdirSync(root + "/.pi/skills/review", { recursive: true });
    mkdirSync(root + "/.pi/prompts", { recursive: true });
    writeFileSync(root + "/AGENTS.md", "project-rule-42");
    writeFileSync(
      root + "/.pi/skills/review/SKILL.md",
      "---\nname: review\ndescription: Review project changes\n---\nreview-rule-42",
    );
    writeFileSync(root + "/.pi/prompts/test.md", "template-rule-42 $1");
    const launch = async () => {
      const h = l.host(
        "node",
        [cli, "server", "--harness", "pi", "--workspace", root],
        {
          AGENTRT_APP_HOME: l.dir,
          AGENTRT_LOCAL_PORT: String(api),
          AGENTRT_MODEL: "fixture",
          OPENAI_BASE_URL: model.url + "/v1",
          OPENAI_API_KEY: "fixture",
        },
      );
      await until(() => h.logs.includes("Runtime http") || h.exitCode !== null);
      assert.equal(h.exitCode, null, h.logs);
      return h;
    };
    const a = await launch();
    const tokens = parseEnv(readFileSync(l.dir + "/local.env", "utf8"));
    const owner = new AgentClient(address(api), tokens.AGENTRT_TOKEN),
      reviewer = new AgentClient(address(api), tokens.AGENTRT_REVIEW_TOKEN);
    assert.equal((await fetch(address(api) + "/chat.js")).status, 200);
    assert.equal(
      (await fetch(address(api) + "/v1/session/list", { method: "POST" }))
        .status,
      401,
    );
    const s = await owner.createSession({ agentId: "pi", title: "workspace" });
    const peer = reviewer.open(s.sessionId);
    await assert.rejects(reviewer.createSession());
    await assert.rejects(peer.snapshot());
    await s.share("reviewer", "viewer");
    await assert.rejects(peer.submit("write"));
    Object.assign(model.options, {
      calls: ["write"],
      arguments: JSON.stringify({ path: "notes.txt", content: "first" }),
    });
    const { turnId } = await s.submit("/test alpha");
    const pending = await until(async () => {
      const v = await peer.snapshot();
      return v.interactions[0] || (v.turns[0]?.status === "failed" && v);
    });
    assert.equal(pending.status, "approval", JSON.stringify(pending));
    assert.ok(!pending.args);
    await assert.rejects(peer.approve(turnId, pending.interactionId, true));
    assert.ok(!existsSync(root + "/notes.txt"));
    const first = JSON.stringify(model.prompts[0].messages);
    assert.match(first, /project-rule-42/);
    assert.match(first, /template-rule-42 alpha/);
    assert.match(first, /Review project changes/);
    const names = model.prompts[0].tools.map((t) => t.function.name);
    for (const name of ["read", "edit", "write", "grep", "find", "ls"])
      assert.ok(names.includes(name), name);
    assert.ok(!names.includes("bash"));
    const cursor = (await peer.snapshot()).cursor;
    await l.stop(a);
    writeFileSync(root + "/AGENTS.md", "CHANGED-RULE");
    const b = await launch();
    await s.share("reviewer", "approver");
    const stream = peer.watch({ cursor, signal: AbortSignal.timeout(10000) });
    assert.equal(
      (await stream.next()).value.event.type,
      "session.members_changed",
    );
    await stream.return();
    assert.equal(
      (await peer.snapshot()).interactions[0].args.path,
      "notes.txt",
    );
    const byCli = (...args) =>
      execFileSync(process.execPath, [cli, ...args, "--session", s.sessionId], {
        env: {
          ...process.env,
          AGENTRT_MODE: "local",
          AGENTRT_URL: address(api),
          AGENTRT_TOKEN: tokens.AGENTRT_REVIEW_TOKEN,
          AGENTRT_HOME: l.dir + "/client",
        },
        encoding: "utf8",
      });
    byCli("approve", turnId, pending.interactionId);
    assert.equal((await completed(peer, turnId)).status, "succeeded");
    assert.equal(readFileSync(root + "/notes.txt", "utf8"), "first");
    assert.doesNotMatch(JSON.stringify(model.prompts.at(-1)), /CHANGED-RULE/);
    assert.match(JSON.stringify(model.prompts.at(-1)), /project-rule-42/);
    await s.share("reviewer", "editor");
    Object.assign(model.options, {
      calls: ["read"],
      arguments: JSON.stringify({ path: "notes.txt" }),
    });
    const next = await peer.submit("/skill:review check notes");
    const done = await completed(s, next.turnId);
    assert.match(done.output, /first/);
    assert.match(JSON.stringify(model.prompts.at(-1)), /review-rule-42/);
    await s.share("reviewer", "revoke");
    await assert.rejects(peer.snapshot());
    const exit = once(b, "exit");
    b.kill("SIGTERM");
    assert.equal((await exit)[0], 0);
  },
);

test("guarded local tools reject escape and support host opt-in", async (t) => {
  const l = lab(t),
    root = l.dir + "/work";
  mkdirSync(root);
  symlinkSync(l.dir, root + "/outside");
  const tools = await codingTools(root, true);
  const handler = tools.wrap(async () => {
    throw Error("unexpected fallback");
  });
  async function call(name, args, defs = tools.definitions) {
    const work = {
      phase: "tools",
      locals: [{ name, args, callId: "call", executionId: "execution" }],
      definition: { tools: defs },
    };
    return (await handler(work, new AbortController().signal, async () => {}))
      .results[0];
  }
  assert.ok((await call("write", { path: "../escape", content: "no" })).failed);
  assert.ok(
    (await call("write", { path: "outside/escape", content: "no" })).failed,
  );
  assert.ok((await call("write", { path: "local.env", content: "no" })).failed);
  assert.ok(!existsSync(l.dir + "/escape"));
  assert.ok(
    (
      await call(
        "write",
        { path: "a.txt", content: "no" },
        tools.definitions.map((t) => ({ ...t, approval: false })),
      )
    ).failed,
  );
  assert.ok(!existsSync(root + "/a.txt"));
  assert.ok(
    !(await call("write", { path: "a.txt", content: "initial" })).failed,
  );
  assert.ok(
    !(
      await call("edit", {
        path: "a.txt",
        edits: [{ oldText: "initial", newText: "updated" }],
      })
    ).failed,
  );
  assert.match((await call("read", { path: "a.txt" })).result, /updated/);
  assert.match((await call("ls", {})).result, /a.txt/);
  writeFileSync(root + "/.env", "updated-secret");
  const matches = await call("grep", { pattern: "updated" });
  assert.match(matches.result, /a.txt:1:updated/);
  assert.doesNotMatch(matches.result, /secret/);
  assert.match((await call("find", { pattern: "*.txt" })).result, /a.txt/);
  assert.equal(
    (await call("bash", { command: "printf ok" })).result.stdout,
    "ok",
  );
});
