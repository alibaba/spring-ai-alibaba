import { resources, resourceCommands, integer } from "./managed-resources.js";
import {
  ManagedAgentClient,
  ManagedChannel,
  type SharedRole,
  type ManagedSession,
  type ManagedSnapshot,
} from "@saa/agent-sdk";
import { managedProfile, pairDirectory, runDevice } from "@saa/agent-sdk/node";
import { parseArgs } from "node:util";
import { createInterface } from "node:readline/promises";
import { stdin, stdout } from "node:process";
import { readFileSync, writeFileSync } from "node:fs";
import { basename } from "node:path";
const help = `saa [--url URL] [--tenant TENANT] [--namespace NAME] [--json]
  login [--user USER]   read password from stdin, or omit --user and use a bearer token
  logout | spaces | agents | environments | create-agent '<definition JSON>'
  init [name] [--model ALIAS] [--environment ID] | agent [show|tools|update FILE.json] | versions [VERSION]
  stores | memory [list|get PATH|put PATH FILE VERSION|versions PATH|delete PATH [--version N] --yes|redact PATH --yes]
  memory create-store NAME | memory bind ID | memory unbind ID --yes  (use --store ID for a non-default store)
  workspaces | workspace [show|create NAME|files|read PATH|write PATH FILE|remove PATH --yes|tools|set-tools JSON_FILE]
  subagent [list|get NAME|put NAME FILE.md|remove NAME --yes]
  skill [list|get NAME|put NAME SKILL.md [RESOURCES.json]|remove NAME --yes]
  mcp [list|catalog|set NAME URL [--allow]|remove NAME --yes]
  workspace revisions | workspace publish | workspace adopt REVISION | workspace apply (publish and adopt)
  Select a draft with --workspace ID, or use the Agent's workspace. Changes apply to new sessions.
  device list | device pair NAME --root DIR | device run ID | device revoke ID --yes
  task retry CHILD_ID TURN_ID | task reconcile CHILD_ID | task reauthorize CHILD_ID REVISION --yes
  recent [--search TEXT] [--unread] [--limit N] [--after CURSOR]
  inbox [--pending|--unread] [--limit N] [--after CURSOR] | inbox business [--after CURSOR] | inbox read-business ID
  deliveries [--after CURSOR] | retry-delivery RUN_ID --yes
  channel claim FILE RUN_ID | channel ack FILE RUN_ID LEASE RECEIPT
  team-audit | inbox [read NOTICE_ID|on|off|watch] | tasks [ROOT_TURN]
  task approve|deny TASK_ID INTERACTION | task steer TASK_ID TEXT | task cancel TASK_ID --yes
  trigger list | trigger once ISO_TIME PROMPT | trigger interval SECONDS PROMPT
  trigger event PROMPT | trigger fire ID EVENT_ID [TEXT] | trigger disable ID --yes
  members | invite USERNAME viewer|contributor|approver [--days N] | revoke USER_ID --yes
  channel connect NAME SUBJECT --out FILE [--days N] | channel disconnect ID --yes
  channel send FILE SUBJECT MESSAGE_ID TEXT | channel status FILE | channel watch FILE
  new [title] [--shared | --team] [--device ID] [--agent ID] [--version N] [--environment ID] | list [--all|--archived] | open ID
  rename TITLE | archive --yes | unarchive | delete-session --yes | bootstrap | capabilities
  runs | messages | events [--cursor CURSOR] | interactions TURN | receipt REQUEST
  convert QUEUED_TURN ACTIVE_TURN REVISION | signal TURN NAME JSON | withdraw TURN SIGNAL
  inject TURN TEXT | resume TURN REVISION | respond TURN INTERACTION JSON
  checkpoints [AFTER] | fork POSITION | restore POSITION CURRENT_POSITION --yes
  budget [LIMIT REVISION] | file ID | artifact ID | unpublish ID --yes
  state [THREAD] [-f] | status | send TEXT [-f] [--request ID] | chat | watch [--cursor CURSOR]
  history [forward|backward] [--cursor CURSOR] | turn TURN | usage [TURN] | evaluation TURN
  edit-queued TURN REVISION TEXT | withdraw-queued TURN REVISION | cancel-batch TURN...
  jobs [PARENT] [--cursor CURSOR] | job-control JOB THREAD steer|cancel|pause|resume [TEXT|REVISION]
  approve TURN INTERACTION | deny TURN INTERACTION | steer TURN TEXT | cancel TURN
  files | upload PATH | download FILE_ID DESTINATION | artifacts | publish FILE_ID
  Select a session with --session ID or use the last opened session in this directory.`;
async function readInput() {
  if (stdin.isTTY)
    throw Error(
      "Provide credentials on stdin using a password manager or a pipe",
    );
  let input = "";
  for await (const b of stdin) input += b;
  return input.replace(/[\r\n]+$/, "");
}
const required = (value: string | undefined, label: string) => {
  if (!value) throw Error("Missing " + label);
  return value;
};
export async function personalCli() {
  const {
    values: v,
    positionals: [cmd, ...args],
  } = parseArgs({
    allowPositionals: true,
    options: {
      managed: { type: "boolean" },
      url: { type: "string" },
      tenant: { type: "string" },
      namespace: { type: "string" },
      user: { type: "string" },
      version: { type: "string" },
      model: { type: "string" },
      workspace: { type: "string" },
      store: { type: "string" },
      allow: { type: "boolean" },
      limit: { type: "string" },
      after: { type: "string" },
      search: { type: "string" },
      unread: { type: "boolean" },
      pending: { type: "boolean" },
      yes: { type: "boolean" },
      all: { type: "boolean" },
      archived: { type: "boolean" },
      session: { type: "string", short: "s" },
      agent: { type: "string", short: "a" },
      environment: { type: "string" },
      device: { type: "string" },
      shared: { type: "boolean" },
      team: { type: "boolean" },
      days: { type: "string" },
      out: { type: "string" },
      root: { type: "string" },
      title: { type: "string" },
      json: { type: "boolean" },
      follow: { type: "boolean", short: "f" },
      cursor: { type: "string" },
      request: { type: "string" },
      help: { type: "boolean", short: "h" },
    },
  });
  const print = (x: unknown) =>
    console.log(JSON.stringify(x, null, v.json ? 0 : 2));
  function display(s: ManagedSnapshot) {
    if (v.json) return print(s);
    console.log(s.title, "·", s.sessionId, "· v" + s.version);
    if (s.role) console.log("Shared session ·", s.role);
    if (s.deviceId) console.log("Paired device", s.deviceId);
    for (const t of s.turns)
      console.log(
        "[" + t.status + "]",
        t.turnId,
        t.author?.username ?? "",
        t.author?.channel ?? "",
        "\n›",
        t.input,
        "\n",
        t.output ?? t.error ?? "",
      );
    const visible = new Set(s.turns.map((turn) => turn.turnId));
    for (const tool of s.tools) {
      if (!visible.has(tool.turnId)) continue;
      const recovery = tool.toolRecovery;
      const label =
        recovery?.state === "verification_required" || tool.status === "unknown"
          ? "Outcome unconfirmed · check before retrying"
          : recovery?.state === "checking"
            ? "Checking original job · " + recovery.failures + " failed checks"
            : recovery?.state === "workspace_unavailable"
              ? "Waiting for workspace"
              : recovery?.state === "retrying"
                ? "Retry scheduled"
                : tool.status;
      console.log("  " + tool.name, "·", label, "·", tool.executionId);
    }
    for (const a of s.interactions)
      console.log(
        a.canRespond ? "Approval" : "Awaiting an approver",
        a.name,
        a.canRespond ? JSON.stringify(a.args) : "",
        "\n",
        a.turnId,
        a.interactionId,
      );
  }
  if (!cmd || v.help || cmd === "help") return console.log(help);
  if (cmd === "device" && args[0] === "run") {
    const stop = new AbortController();
    const shutdown = () => stop.abort();
    process.once("SIGINT", shutdown);
    process.once("SIGTERM", shutdown);
    await runDevice(required(args[1], "device ID"), stop.signal);
    return;
  }
  if (v.device && cmd !== "new")
    throw Error("Choose --device when creating a new session");
  if ((v.shared || v.team) && (cmd !== "new" || v.device))
    throw Error("Use new --shared without a device");
  if (
    cmd === "channel" &&
    ["send", "status", "watch", "claim", "ack"].includes(args[0])
  ) {
    const channel = new ManagedChannel(
      JSON.parse(readFileSync(required(args[1], "binding file"), "utf8")),
    );
    if (args[0] === "send")
      return print(
        await channel.receive(
          required(args[2], "subject"),
          required(args[3], "message ID"),
          args.slice(4).join(" "),
        ),
      );
    if (args[0] === "claim")
      return print(
        await channel.session.claimDelivery(required(args[2], "run id")),
      );
    if (args[0] === "ack")
      return print(
        await channel.session.ackDelivery(
          required(args[2], "run id"),
          required(args[3], "lease"),
          { receipt: required(args[4], "receipt") },
        ),
      );
    if (args[0] === "status") return display(await channel.session.snapshot());
    for await (const event of channel.watch()) print(event);
    return;
  }
  const profile = managedProfile(v.url);
  if (cmd === "login") {
    const token = v.user
      ? (
          await ManagedAgentClient.login(
            profile.base,
            v.user,
            await readInput(),
          )
        ).token
      : process.env.SAA_TOKEN || (await readInput()).trim();
    const spaces = await ManagedAgentClient.spaces(profile.base, token);
    profile.store(token, spaces);
    return print({ authenticated: true, endpoint: profile.base, spaces });
  }
  const { client, remember, selected } = await profile.connect(v);
  if (cmd === "device") {
    const [operation, id] = args;
    if (!operation || operation === "list")
      return print(await client.devices());
    if (operation === "pair")
      return print(
        await pairDirectory(
          client,
          required(id, "device name"),
          required(v.root, "--root"),
        ),
      );
    if (operation === "revoke" && v.yes) {
      await client.revokeDevice(required(id, "device ID"));
      return print({ revoked: id });
    }
    throw Error("Use device list, pair, run, or revoke ID --yes");
  }
  if (cmd === "logout") {
    try {
      await client.logout();
    } finally {
      profile.clear();
    }
    return print({ signedOut: true });
  }
  const query = {
    limit: v.limit ? integer(v.limit, "limit") : 30,
    after: v.after,
    q: v.search,
  };
  if (cmd === "inbox") {
    const options = {
      ...query,
      filter: v.pending
        ? ("pending" as const)
        : v.unread
          ? ("unread" as const)
          : ("all" as const),
    };
    if (args[0] === "business")
      return print(
        await client.businessInbox({ cursor: v.after, limit: query.limit }),
      );
    if (args[0] === "read-business")
      return print(
        await client.readBusinessNotice(
          required(args[1], "business notice ID"),
        ),
      );
    if (!args[0]) return print(await client.unifiedInbox(options));
    const action = args[0];
    if (action === "watch") {
      let prior = "";
      for (;;) {
        const feed = await client.unifiedInbox(options);
        const next = JSON.stringify(feed);
        if (next !== prior) {
          print(feed);
          prior = next;
        }
        await new Promise((resolve) => setTimeout(resolve, 3000));
      }
    }
    if (action && !["read", "on", "off"].includes(action))
      throw Error("Use inbox, read, on, off or watch");
    return print(
      await client.inboxPage(
        action === "read"
          ? { read: [required(args[1], "notice ID")] }
          : action
            ? { notifications: action === "on" }
            : {},
      ),
    );
  }
  if (cmd === "spaces") return print(await client.spaces());
  if (cmd === "agents") return print(await client.agents());
  if (cmd === "environments") return print(await client.environments());
  if (cmd === "create-agent")
    return print(
      await client.createAgent(JSON.parse(args.join(" ")), v.request),
    );
  if (resourceCommands.has(cmd))
    return print(await resources(client, cmd, args, v));
  if (cmd === "list" || cmd === "recent") {
    const page = await client.recent({
      ...query,
      agentId: v.agent,
      lifecycle: v.all ? "all" : v.archived ? "archived" : "active",
      filter: v.unread ? "unread" : "all",
    });
    return print(cmd === "recent" ? page : page.items);
  }
  const create = async (title: string) => {
    const agent = v.agent || process.env.SAA_AGENT;
    const agentId = agent || (await client.resolveAgentId());
    return client.createSession({
      agentId: required(agentId, "--agent ID"),
      title,
      deviceId: v.device,
      collaborative: v.shared || v.team || undefined,
      teamwork: v.team || undefined,
      environmentId: v.environment,
      version: v.version ? integer(v.version, "version") : undefined,
      requestId: cmd === "new" ? v.request : undefined,
    });
  };
  if (cmd === "new" || cmd === "open") {
    const s =
      cmd === "new"
        ? await create(v.title || args.join(" ") || "New session")
        : client.open(required(args[0], "session ID"));
    const snapshot = await s.snapshot();
    remember(s.sessionId);
    return display(snapshot);
  }
  let s: ManagedSession;
  if (v.session || selected) {
    s = client.open(v.session || selected);
    if (v.agent && (await s.view()).agentId !== v.agent)
      throw Error(
        "Different agent selected. Create a new session or specify --session",
      );
  } else if (cmd === "chat" || cmd === "send") {
    s = await create(v.title || args.join(" ").slice(0, 60) || "New session");
    remember(s.sessionId);
  } else throw Error("Use new, open or --session first");
  const until = v.days
    ? Date.now() + integer(v.days, "days") * 86400000
    : undefined;
  if (cmd === "deliveries") return print(await s.deliveries(v.after));
  if (cmd === "retry-delivery") {
    if (!v.yes) throw Error("Check the provider receipt first, then use --yes");
    const item = (await s.deliveries(v.after)).items.find(
      (r) => r.runId === args[0],
    );
    if (!item)
      throw Error("Run not found on this page. Check deliveries and --after");
    return print(await s.retryDelivery(item, v.request));
  }
  if (cmd === "team-audit") return print(await s.teamAudit());
  if (cmd === "tasks") return print(await s.taskTree(args[0]));
  if (cmd === "task") {
    if (args[0] === "reconcile" || args[0] === "reauthorize") {
      const d = (await s.teamAudit()).find((x) => x.sessionId === args[1]);
      if (!d?.executionId)
        throw Error("Expected a pending execution. Check team-audit");
      if (args[0] === "reconcile")
        return print(await s.reconcileTask(d, v.request));
      if (!v.yes || String(d.revision) !== args[2])
        throw Error(
          "Review team-audit and supply the current revision with --yes",
        );
      return print(await s.reauthorizeTask(d, v.request));
    }
    const task = (await s.taskTree()).tasks.find(
      (t) =>
        t.parentId &&
        t.sessionId === args[1] &&
        (args[0] !== "retry" || t.runId === args[2]),
    );
    if (!task) throw Error("No such child in this session");
    if (args[0] === "retry") return print(await s.retryTask(task, v.request));
    if (args[0] === "approve" || args[0] === "deny")
      return print(
        await s.respondTask(
          task,
          required(args[2], "interaction ID"),
          args[0] === "approve",
          v.request,
        ),
      );
    if (args[0] === "cancel" && v.yes)
      return print(await s.cancelTask(task, v.request));
    if (args[0] === "steer")
      return print(
        await s.steerTask(
          task,
          required(args.slice(2).join(" "), "input"),
          v.request,
        ),
      );
    throw Error("Use task approve, deny, steer or cancel ID --yes");
  }
  if (cmd === "trigger") {
    const [kind, id, event] = args;
    if (!kind || kind === "list") return print(await s.triggers());
    if (kind === "disable" && v.yes)
      return print(
        await s.disableTrigger(required(id, "trigger ID"), v.request),
      );
    if (kind === "fire")
      return print(
        await s.fireTrigger(
          required(id, "trigger ID"),
          required(event, "event ID"),
          args.slice(3).join(" "),
          v.request,
        ),
      );
    const input = required(
      args.slice(kind === "event" ? 1 : 2).join(" "),
      "prompt",
    );
    if (kind === "event")
      return print(await s.createTrigger({ kind, input }, v.request));
    if (kind === "once")
      return print(
        await s.createTrigger({ kind, input, at: Date.parse(id) }, v.request),
      );
    if (kind === "interval") {
      const everyMs = integer(id, "seconds") * 1000;
      return print(
        await s.createTrigger(
          { kind, input, at: Date.now() + everyMs, everyMs },
          v.request,
        ),
      );
    }
    throw Error(
      "Use trigger list, once, interval, event, fire or disable ID --yes",
    );
  }
  if (cmd === "members") return print(await s.members());
  if (cmd === "invite")
    return print(
      await s.invite(
        required(args[0], "username"),
        required(args[1], "role") as SharedRole,
        until,
        v.request,
      ),
    );
  if (cmd === "revoke" && v.yes)
    return print(await s.revoke(required(args[0], "user ID"), v.request));
  if (cmd === "channel") {
    if (args[0] === "disconnect" && v.yes)
      return print(
        await s.disconnectChannel(required(args[1], "channel ID"), v.request),
      );
    if (args[0] !== "connect")
      throw Error(
        "Use channel connect NAME SUBJECT --out FILE or disconnect ID --yes",
      );
    const file = required(v.out, "--out");
    const binding = await s.connectChannel(
      required(args[1], "channel"),
      required(args[2], "subject"),
      until,
      v.request,
    );
    try {
      writeFileSync(file, JSON.stringify(binding), { mode: 0o600, flag: "wx" });
    } catch (error) {
      await s.disconnectChannel(binding.id);
      throw error;
    }
    return print({ id: binding.id, expiresAt: binding.expiresAt });
  }
  const watch = async (target?: string) => {
    for await (const u of s.watch({
      cursor: v.cursor,
      fromSnapshot: !v.cursor,
      preview: !v.json,
    })) {
      if (u.type === "snapshot") {
        display(u.snapshot);
        if (
          target &&
          u.snapshot.turns.some(
            (t) =>
              t.turnId === target &&
              ["succeeded", "failed", "canceled"].includes(t.status),
          )
        )
          return;
      } else if (u.type === "preview") {
        stdout.write(u.preview.data?.text ?? "");
      } else {
        const e = u.event;
        if (v.json) print(e);
        else if (
          [
            "run.waiting",
            "run.succeeded",
            "run.failed",
            "run.canceled",
            "run.cancelled",
            "tool.retry",
            "tool.restarted",
            "tool.started",
            "tool.unknown",
            "tool.deferred",
            "tool.observation_failed",
            "tool.observation_resumed",
            "tool.succeeded",
            "tool.failed",
            "tool.canceled",
          ].includes(e.type) ||
          e.type.startsWith("interaction.") ||
          e.type.startsWith("approval.")
        ) {
          const state = await s.snapshot();
          display({
            ...state,
            turns: state.turns.filter(
              (t) => t.turnId === (e.turnId ?? e.runId),
            ),
          });
        }
        if (
          target &&
          (e.turnId ?? e.runId) === target &&
          [
            "run.succeeded",
            "run.failed",
            "run.canceled",
            "run.cancelled",
          ].includes(e.type)
        )
          return;
      }
    }
  };
  const send = async (input: string, follow: boolean) => {
    const key = v.request || crypto.randomUUID();
    if (!v.json) console.error("Session", s.sessionId, "Request", key);
    const receipt = await s.submit(input, { requestId: key });
    print({ sessionId: s.sessionId, ...receipt });
    if (follow) await watch(receipt.turnId);
  };
  if (cmd === "chat") {
    if (v.request) throw Error("Use --request with a single send");
    const rl = createInterface({ input: stdin, output: stdout });
    try {
      while (true) {
        const line = (await rl.question("› ")).trim();
        if (line === "/exit") break;
        if (line) await send(line, true);
      }
    } finally {
      rl.close();
    }
    return;
  }
  switch (cmd) {
    case "bootstrap":
      return print(await s.bootstrap());
    case "capabilities":
      return print(await s.capabilities());
    case "jobs":
      return print(await s.jobs(args[0], v.cursor));
    case "job-control": {
      const job = {
        jobId: required(args[0], "job"),
        threadId: required(args[1], "thread"),
      };
      const action = required(args[2], "command");
      if (action === "steer")
        return print(
          await s.controlJob(
            job,
            { action, input: required(args.slice(3).join(" "), "input") },
            v.request,
          ),
        );
      if (action === "resume")
        return print(
          await s.controlJob(
            job,
            { action, expectedRevision: integer(args[3], "revision") },
            v.request,
          ),
        );
      if (action === "cancel" || action === "pause")
        return print(await s.controlJob(job, { action }, v.request));
      throw Error("Use steer, resume, pause or cancel");
    }
    case "evaluation":
      return print(await s.evaluation(required(args[0], "turn")));
    case "edit-queued":
      return print(
        await s.editQueued(
          required(args[0], "turn"),
          integer(args[1], "revision"),
          required(args.slice(2).join(" "), "input"),
          v.request,
        ),
      );
    case "withdraw-queued":
      return print(
        await s.withdrawQueued(
          required(args[0], "turn"),
          integer(args[1], "revision"),
          v.request,
        ),
      );
    case "cancel-batch":
      return print(await s.cancelBatch(args, v.request));
    case "history":
      return print(
        await s.history(
          v.cursor,
          100,
          args[0] === "backward" ? "backward" : "forward",
        ),
      );
    case "runs":
      return print(await s.listRuns(v.cursor));
    case "events":
      return print(await s.listEvents(v.cursor));
    case "messages":
      return print(await s.listMessages(v.cursor));
    case "interactions":
      return print(await s.interactions(required(args[0], "turn")));
    case "receipt":
      return print(await s.receipt(required(args[0], "request")));
    case "rename":
      return print((await s.rename(args.join(" "), v.request)).metadata);
    case "archive":
    case "unarchive":
    case "delete-session":
      if (cmd !== "unarchive" && !v.yes)
        throw Error("This cancels active tasks. Confirm with --yes");
      return print(
        (
          await s.lifecycle(
            cmd === "archive"
              ? "archived"
              : cmd === "unarchive"
                ? "active"
                : "deleted",
            v.request,
          )
        ).lifecycle,
      );
    case "convert":
      return print(
        await s.convertQueuedToSteer(
          required(args[0], "queued turn"),
          required(args[1], "running turn"),
          integer(args[2], "revision"),
          v.request,
        ),
      );
    case "inject":
      return print(
        await s.inject(
          required(args[0], "turn"),
          required(args.slice(1).join(" "), "input"),
          v.request,
        ),
      );
    case "respond":
      return print(
        await s.respond(
          required(args[0], "turn"),
          required(args[1], "interaction"),
          JSON.parse(required(args[2], "response")),
          v.request,
        ),
      );
    case "resume":
      return print(
        await s.resume(
          required(args[0], "turn"),
          integer(args[1], "revision"),
          v.request,
        ),
      );
    case "signal":
      return print(
        await s.signal(
          required(args[0], "turn"),
          required(args[1], "name"),
          JSON.parse(required(args[2], "value")),
          v.request,
        ),
      );
    case "withdraw":
      return print(
        await s.withdraw(
          required(args[0], "turn"),
          required(args[1], "signal"),
          v.request,
        ),
      );
    case "checkpoints":
      return print(await s.checkpoints(integer(args[0] ?? "0", "after")));
    case "fork": {
      const branch = await s.fork(integer(args[0], "position"), v.request);
      const snapshot = await branch.snapshot();
      remember(branch.sessionId);
      return display(snapshot);
    }
    case "restore":
      if (!v.yes) throw Error("Confirm rollback with --yes");
      return print(
        await s.restore(
          integer(args[0], "position"),
          integer(args[1], "current position"),
          v.request,
        ),
      );
    case "budget":
      return print(
        args.length
          ? await s.setBudget(
              integer(args[0], "limit"),
              integer(args[1], "revision"),
              v.request,
            )
          : await s.budget(),
      );
    case "file":
      return print(await s.file(required(args[0], "file ID")));
    case "artifact":
      return print(await s.artifact(required(args[0], "artifact ID")));
    case "unpublish":
      if (!v.yes) throw Error("Confirm with --yes");
      return print(
        await s.deleteArtifact(required(args[0], "artifact ID"), v.request),
      );
    case "state": {
      const threadId = args[0] ?? "main";
      if (!v.follow) {
        const thread = (await s.snapshot()).threads.find(
          (x) => x.threadId === threadId,
        );
        if (!thread?.observable) throw Error("No public state for thread");
        return print(thread.observable);
      }
      for await (const state of s.watchState(threadId)) print(state);
      return;
    }
    case "status":
      return display(await s.snapshot());
    case "watch":
      return watch();
    case "send":
      return send(args.join(" "), !!v.follow);
    case "turn":
      return print(await s.run(required(args[0], "turn")));
    case "usage":
      return print(await s.usage(args[0]));
    case "files":
      return print(await s.files(v.cursor));
    case "artifacts":
      return print(await s.artifacts(v.cursor));
    case "approve":
    case "deny":
      return print(
        await s.approve(
          required(args[0], "turn"),
          required(args[1], "interaction"),
          cmd === "approve",
          v.request,
        ),
      );
    case "steer":
      return print(
        await s.steer(
          required(args[0], "turn"),
          required(args.slice(1).join(" "), "input"),
          v.request,
        ),
      );
    case "cancel":
      return print(await s.cancel(required(args[0], "turn"), v.request));
    case "upload":
      return print(
        await s.upload(
          basename(args[0]),
          readFileSync(args[0]).toString("base64"),
          undefined,
          v.request,
        ),
      );
    case "download": {
      const { base64, ...meta } = await s.download(
        required(args[0], "file ID"),
      );
      writeFileSync(args[1], Buffer.from(base64, "base64"), {
        flag: "wx",
        mode: 0o600,
      });
      return print(meta);
    }
    case "publish":
      return print(await s.publish(required(args[0], "file ID"), v.request));
    default:
      throw Error("Unknown command. Run saa help");
  }
}
