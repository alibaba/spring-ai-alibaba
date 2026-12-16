import test from "node:test";
import assert from "node:assert/strict";
import {
  AgentClient,
  ManagedAgentClient,
} from "../sdk/agent/typescript/dist/index.js";
const base = "https://managed.test";
const space = { tenant: "a", name: "personal", kind: "personal" };
const client = new ManagedAgentClient(base, "access", space);
const session = client.open("session1");
const view = (sequence = "1") => ({
  id: "session1",
  namespace: "personal",
  tenant: "a",
  lifecycle: "active",
  metadata: { title: "conversation" },
  resource: { agentVersion: 3 },
  agentId: "agent",
  snapshot: {
    cursor: "at" + sequence,
    sequence,
    session: { sessionId: "session1" },
    runs: [
      {
        runId: "turn",
        thread: { threadId: "main" },
        status: "WAITING",
        inputMessageId: "in",
      },
    ],
    projection: {
      messages: { in: { text: "Build" } },
      interactions: {
        prompt: {
          kind: "confirmation",
          status: "pending",
          id: "decision",
          runId: "attempt",
          turnId: "turn",
          call: { name: "execute" },
        },
        automatic: { kind: "confirmation", automatic: true, status: "pending" },
        internal: { kind: "external_execution", status: "pending" },
      },
    },
  },
});
const event = (sequence, sessionId = "session1") => ({
  session: { sessionId },
  sequence,
  eventId: "e" + sequence,
  cursor: "at" + sequence,
  schemaVersion: "1",
  type: "run.started",
  data: {},
});
const stream = (...values) => {
  const wire = values
    .map(
      (v) => "event: " + v.type + "\r\ndata: " + JSON.stringify(v) + "\r\n\r\n",
    )
    .join("");
  const bytes = new TextEncoder().encode(wire);
  return new Response(
    new ReadableStream({
      start(controller) {
        for (let i = 0; i < bytes.length; i += 3)
          controller.enqueue(bytes.slice(i, i + 3));
        controller.close();
      },
    }),
    { headers: { "Content-Type": "text/event-stream" } },
  );
};
test("personal namespace selection and tenant-qualified catalog", async (t) => {
  const spaces = [{ ...space, name: "team", kind: "shared" }, space];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (url.endsWith("/api/v1/me/scope"))
      return Response.json({ namespaces: spaces });
    assert.equal(url, base + "/api/v1/agents?tenant=a&namespace=personal");
    assert.equal(init.headers["X-Managed-Agents-Namespace"], "personal");
    return Response.json({ items: [] });
  });
  const platform = await ManagedAgentClient.connect(base, "access");
  await platform.agents();
  await assert.rejects(
    ManagedAgentClient.connect(base, "access", { namespace: "other" }),
    (e) => e.status === 403,
  );
  spaces.pop();
  await assert.rejects(
    ManagedAgentClient.connect(base, "access"),
    (e) => e.status === 403,
  );
});
test("only pending human confirmations address the logical turn", async (t) => {
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (init.method === "GET") return Response.json(view());
    assert.equal(init.headers["Idempotency-Key"], "decision1");
    assert.deepEqual(JSON.parse(init.body), {
      operation: "respond",
      payload: { runId: "turn", interactionId: "decision", response: false },
    });
    return Response.json({});
  });
  const snap = await session.snapshot();
  assert.equal(snap.turns[0].input, "Build");
  assert.equal(snap.interactions.length, 1);
  const a = snap.interactions[0];
  await session.approve(a.turnId, a.interactionId, false, "decision1");
});
test("split SSE frames, duplicate suppression, preview and cursor continuity", async (t) => {
  let attempt = 0;
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (init.method === "GET") return Response.json(view());
    assert.equal(init.headers["Last-Event-ID"], attempt === 0 ? "at1" : "at2");
    if (attempt++ === 0)
      return stream(
        event("1"),
        { type: "message.delta", data: { text: "你好" } },
        event("2"),
      );
    return stream(event("2"), event("3"));
  });
  const result = [];
  for await (const u of session.watch({
    preview: true,
    fromSnapshot: true,
    signal: AbortSignal.timeout(3000),
  })) {
    result.push(
      u.type === "preview"
        ? u.preview.data.text
        : u.type === "snapshot"
          ? u.snapshot.cursor
          : u.event.cursor,
    );
    if (result.at(-1) === "at3") break;
  }
  assert.deepEqual(result, ["at1", "你好", "at2", "at3"]);
});
test("an event gap requires a new snapshot before later events", async (t) => {
  let attempts = 0;
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (init.method === "GET") return Response.json(view("5"));
    if (!attempts++) return stream(event("4"));
    assert.equal(init.headers["Last-Event-ID"], "at5");
    return stream(event("6"));
  });
  const values = [];
  for await (const u of session.watch({
    cursor: "at1",
    sequence: "1",
    signal: AbortSignal.timeout(3000),
  })) {
    values.push(u.type === "snapshot" ? u.snapshot.cursor : u.event.cursor);
    if (values.length === 2) break;
  }
  assert.deepEqual(values, ["at5", "at6"]);
});
test("scope mismatch and lost authorization stop the reader", async (t) => {
  const fetch = t.mock.method(globalThis, "fetch", async () =>
    stream(event("1", "different")),
  );
  await assert.rejects(session.watch().next(), (e) => e.code === "PROTOCOL");
  fetch.mock.mockImplementation(async () =>
    Response.json({ error: "forbidden" }, { status: 403 }),
  );
  await assert.rejects(session.watch().next(), (e) => e.status === 403);
  assert.equal(fetch.mock.callCount(), 2);
});

test("a lost submit response is reconciled against the same request, without replay", async (t) => {
  const operations = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    assert.equal(url, base + "/v1/sessions/session1/requests");
    const cmd = JSON.parse(init.body);
    operations.push(cmd.operation);
    if (cmd.operation === "submit") {
      assert.equal(init.headers["Idempotency-Key"], "stable");
      throw new TypeError("connection closed");
    }
    assert.equal(cmd.payload.requestId, "stable");
    return Response.json({
      status: "applied",
      result: { runId: "first", requestId: "stable" },
    });
  });
  assert.equal(
    (await session.submit("hello", { requestId: "stable" })).turnId,
    "first",
  );
  assert.deepEqual(operations, ["submit", "receipt"]);
});
test("unverified and rejected submissions never start another run", async (t) => {
  const fetch = t.mock.method(globalThis, "fetch", async (_url, init) => {
    if (JSON.parse(init.body).operation === "submit")
      return new Response(null, { status: 503 });
    return Response.json({
      result: { requestId: "somebody-else", runId: "wrong" },
    });
  });
  await assert.rejects(
    session.submit("hello", { requestId: "id" }),
    (err) => err.code === "UNCERTAIN",
  );
  fetch.mock.mockImplementation(async () =>
    Response.json({ error: "unsupported" }, { status: 409 }),
  );
  await assert.rejects(session.submit("hello"), (err) => err.status === 409);
  assert.equal(fetch.mock.callCount(), 3);
});
test("bootstrap accepts an empty projection and keeps capability errors visible", async (t) => {
  const initial = view();
  initial.snapshot.projection = null;
  initial.snapshot.runs = [];
  const fetch = t.mock.method(globalThis, "fetch", async (url, init) =>
    init.method === "GET"
      ? Response.json(initial)
      : Response.json({ fork: false, commands: ["submit"] }),
  );
  const { snapshot, capabilities } = await session.bootstrap();
  assert.equal(snapshot.cursor, "at1");
  assert.equal(snapshot.turns.length, 0);
  assert.equal(capabilities.fork, false);
  fetch.mock.mockImplementation(async () =>
    Response.json({ error: "unavailable" }, { status: 409 }),
  );
  await assert.rejects(session.fork(3), (err) => err.status === 409);
});
test("private resources reject invalid paths and stale agent publications", async (t) => {
  const fetch = t.mock.method(globalThis, "fetch", async () =>
    Response.json({ definition: { version: 2 } }),
  );
  for (const path of [
    "../notes",
    "/notes",
    "notes//file",
    "versions/private",
    "notes/./file",
  ]) {
    assert.throws(() => client.memory("store").get(path));
  }
  assert.throws(() => client.memory("store").put("profile.md", "hello", -1));
  assert.equal(fetch.mock.callCount(), 0);
  await assert.rejects(
    client.adoptWorkspace("a", "w", 1, 1),
    (err) => err.status === 409,
  );
  assert.equal(fetch.mock.callCount(), 1);
});
test("workspace MCP editing preserves other tools and defaults to explicit approval", async (t) => {
  const tools = [{ type: "agent_toolset", defaultConfig: { enabled: false } }];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (init.method === "GET")
      return Response.json({
        tools,
        mcpServers: [{ name: "old", url: "https://old.test/mcp" }],
      });
    assert.equal(init.method, "PUT");
    const value = JSON.parse(init.body);
    assert.deepEqual(value.tools[0], tools[0]);
    assert.equal(value.mcpServers.length, 2);
    assert.equal(
      value.tools[1].defaultConfig.permissionPolicy.type,
      "always_ask",
    );
    return Response.json(value);
  });
  const updated = await client
    .workspace("w")
    .setMcp({ name: "new", url: "https://new.test/mcp", transport: "http" });
  assert.equal(updated.mcpServers[1].name, "new");
});

test("inbox follows empty pages and batches read receipts across sessions", async (t) => {
  const batches = [];
  const read = new Set();
  const ids = Array.from({ length: 1001 }, (_, i) => String(i));
  t.mock.method(globalThis, "fetch", async (url, init) => {
    assert.equal(url, base + "/v1/sessions/inbox");
    const body = JSON.parse(init.body);
    assert.ok(body.read.length <= 1000);
    if (!body.after) {
      batches.push(body.read.length);
      return Response.json({
        items: [],
        nextCursor: "root:first",
        notifications: true,
      });
    }
    assert.equal(body.after, "root:first");
    body.read.forEach((id) => read.add(id));
    return Response.json({
      notifications: body.notifications ?? true,
      items: [
        { id: "done", unread: false },
        { id: "active", unread: true },
        { id: "review", interactionId: "review-me", unread: false },
      ],
    });
  });
  const inbox = await client.inbox({ read: ids, notifications: false });
  assert.deepEqual(batches, [1000, 1]);
  assert.deepEqual([...read], ids);
  assert.equal(inbox.notifications, false);
  assert.deepEqual(
    inbox.items.map((n) => n.id),
    ["review", "active", "done"],
  );
});

test("subagent commands use the root URL and only pass the child reference", async (t) => {
  const ref = {
    sessionId: "child-1",
    runId: "child-turn",
    rootRunId: "main-turn",
  };
  const task = { ...ref, output: "sensitive result" };
  const bodies = [];
  t.mock.method(globalThis, "fetch", async (url, init) => {
    assert.equal(url, base + "/v1/sessions/session1/requests");
    bodies.push(JSON.parse(init.body));
    return Response.json({});
  });
  await session.respondTask(task, "confirmation", true);
  await session.steerTask(task, "continue");
  await session.cancelTask(task);
  assert.deepEqual(bodies, [
    {
      operation: "respondTask",
      payload: { ...ref, interactionId: "confirmation", response: true },
    },
    { operation: "steerTask", payload: { ...ref, input: "continue" } },
    { operation: "cancelTask", payload: ref },
  ]);
});

test("message history and live events have separate endpoints and cursors", async (t) => {
  t.mock.method(globalThis, "fetch", async (url, init) => {
    if (init.method === "GET") {
      const { pathname, searchParams } = new URL(url);
      assert.ok(pathname.endsWith("/events"));
      assert.equal(searchParams.get("cursor"), "e1");
      return Response.json({ events: [], cursor: "e2", highWatermark: "e2" });
    }
    assert.deepEqual(JSON.parse(init.body), {
      operation: "history",
      payload: { cursor: "m1", limit: 2 },
    });
    return Response.json({ items: [], cursor: "m2" });
  });
  assert.equal((await session.history("m1", 2)).cursor, "m2");
  assert.equal((await session.listEvents("e1")).cursor, "e2");
});

test("queue and job controls carry the correct identity, revision and thread", async (t) => {
  const requests = [];
  t.mock.method(globalThis, "fetch", async (_url, init) => {
    requests.push(JSON.parse(init.body));
    return Response.json({ items: [] });
  });
  await session.editQueued("a", 2, "new");
  await session.withdrawQueued("a", 3);
  await session.cancelBatch(["b", "c"]);
  await session.jobs("parent", "cursor", 2);
  await session.controlJob(
    { jobId: "child", threadId: "branch" },
    { action: "steer", input: "continue" },
  );
  await session.history(undefined, 5, "backward");
  await session.evaluation("d");
  assert.deepEqual(requests, [
    {
      operation: "editQueued",
      payload: { runId: "a", expectedInputRevision: 2, input: "new" },
    },
    {
      operation: "withdrawQueued",
      payload: { runId: "a", expectedInputRevision: 3 },
    },
    { operation: "cancelBatch", payload: { runIds: ["b", "c"] } },
    {
      operation: "jobs",
      payload: { parentId: "parent", cursor: "cursor", limit: 2 },
    },
    {
      operation: "steer",
      payload: { runId: "child", threadId: "branch", input: "continue" },
    },
    { operation: "history", payload: { limit: 5, direction: "backward" } },
    { operation: "evaluation", payload: { runId: "d" } },
  ]);
});

test("tool status and approval point to the same durable execution across client reloads", async (t) => {
  const v = view();
  const projection = v.snapshot.projection;
  projection.interactions.prompt.requestId = "exec-2";
  const toolRecovery = { state: "verification_required" };
  projection.tools = {
    one: {
      runId: "turn",
      data: {
        name: "work",
        callId: "same",
        executionId: "exec-1",
        status: "unknown",
        toolRecovery,
      },
    },
    two: {
      runId: "turn",
      data: {
        name: "work",
        callId: "same",
        executionId: "exec-2",
        status: "approval",
      },
    },
  };
  t.mock.method(globalThis, "fetch", async () => Response.json(v));
  const snap = await session.snapshot();
  assert.deepEqual(
    snap.tools.map((item) => item.executionId),
    ["exec-1", "exec-2"],
  );
  assert.equal(snap.interactions[0].executionId, snap.tools[1].executionId);
  assert.deepEqual(snap.tools[0].toolRecovery, toolRecovery);
});

test("state stream recovers a missed patch from an authorized snapshot and follows only its thread", async (t) => {
  let reads = 0;
  const patch = (seq, threadId, baseVersion, value) => ({
    ...event(String(seq)),
    type: "state.patch",
    threadId,
    data: {
      baseVersion,
      version: baseVersion + 1,
      patch: [{ op: "add", path: "/value", value }],
    },
  });
  t.mock.method(globalThis, "fetch", async (_url, init) => {
    if (init.method === "GET") {
      const current = reads++ === 0 ? 1 : 5;
      const v = view(String(current));
      v.snapshot.projection.threads = {
        main: {
          threadId: "main",
          observable: { version: current, value: { value: current } },
          private: "hidden",
        },
      };
      return Response.json(v);
    }
    return reads === 1
      ? stream(
          patch(2, "other", 1, 27),
          patch(3, "main", 1, 2),
          patch(4, "main", 3, 4),
        )
      : stream(patch(6, "main", 4, 5), patch(7, "main", 5, 6));
  });
  const states = [];
  for await (const item of session.watchState("main", { reconnect: false })) {
    states.push([item.version, item.value.value]);
    assert.equal(JSON.stringify(item).includes("hidden"), false);
    item.value.value = -1;
  }
  assert.deepEqual(states, [
    [1, 1],
    [2, 2],
    [5, 5],
    [6, 6],
  ]);
  assert.equal(reads, 2);
});

test("shared observers and read-only credentials cannot answer or inspect approval arguments", async (t) => {
  const v = view();
  v.collaborative = true;
  const item = v.snapshot.projection.interactions.prompt;
  item.call.arguments = { foo: "hidden" };
  t.mock.method(globalThis, "fetch", async () => Response.json(v));
  for (const role of ["viewer", "contributor", "approver", "owner"]) {
    v.role = role;
    const [prompt] = (await session.snapshot()).interactions;
    const granted = role === "owner" || role === "approver";
    assert.equal(prompt.canRespond, granted);
    assert.deepEqual(prompt.args, granted ? item.call.arguments : {});
  }
  v.collaborative = false;
  item.canRespond = false;
  const [read] = (await session.snapshot()).interactions;
  assert.equal(read.canRespond, false);
  assert.deepEqual(read.args, {});
});

test("shared SDK keeps private cloud sessions private and maps contributor permissions", async (t) => {
  const data = view();
  const common = new AgentClient(client).open(data.id);
  t.mock.method(globalThis, "fetch", async () => Response.json(data));
  const localView = await common.snapshot();
  assert.equal(localView.collaborative, false);
  assert.equal(localView.closed, false);
  assert.equal(localView.role, "owner");
  assert.equal(localView.turns[0].turnId, "turn");
  data.collaborative = true;
  data.role = "contributor";
  const shared = await common.snapshot();
  assert.equal(shared.collaborative, true);
  assert.equal(shared.role, "editor");
  assert.equal(shared.interactions[0].canRespond, false);
});
