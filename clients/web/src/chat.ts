import {
  AgentClient,
  delay,
  type AgentSession as Session,
  type ChatSnapshot as Snapshot,
  type Role,
  type Data,
} from "@agentrt/agent-sdk";

import { mountPlacement } from "./placement.js";
let placement: ReturnType<typeof mountPlacement> | undefined;
const mode =
  document.documentElement.dataset.mode === "cloud" ? "cloud" : "local";
const el = (id: string) => document.getElementById(id)!;
const field = (id: string) => el(id) as HTMLInputElement;
function element(tag: string, text: string, cls = "") {
  const node = document.createElement(tag);
  node.className = cls;
  node.textContent = text;
  return node;
}
function action(button: HTMLElement, fn: () => Promise<unknown>) {
  button.onclick = () => {
    void attempt(fn);
  };
  return button;
}
function form(id: string, fn: () => Promise<unknown>) {
  el(id).onsubmit = (e) => {
    e.preventDefault();
    void attempt(fn);
  };
}
async function attempt(fn: () => Promise<unknown>) {
  el("error").textContent = "";
  try {
    await fn();
  } catch (e) {
    el("error").textContent = (e as Error).message;
  }
}
let client: AgentClient,
  session: Session | undefined,
  subscription: AbortController | undefined;
let snapshot: Snapshot | undefined;
const previews = new Map<string, { run: string; text: string }>();
const roles = {
  owner: "所有者",
  editor: "协作",
  viewer: "旁观",
  approver: "审批",
};
const states: Record<string, string> = {
  running: "执行中",
  waiting: "等待中",
  queued: "排队中",
  paused: "已暂停",
  canceling: "正在取消",
  succeeded: "已完成",
  failed: "失败",
  interrupted: "已中断",
  canceled: "已取消",
};
const active = () =>
  snapshot?.turns.find(
    (t) =>
      t.threadId === field("thread").value &&
      ["running", "waiting", "paused"].includes(t.status),
  );
const windowSize = 40;
let historyPage: HTMLElement | undefined;
let historyCursor: string | undefined;

let browseRequest = 0;
async function browse(current: Session, cursor?: string) {
  const request = ++browseRequest;
  const page = await current.history({
    direction: "backward",
    limit: 60,
    cursor,
  });
  if (current !== session || request !== browseRequest) return;
  const body = element("section", "");
  const rows = page.items
    .slice()
    .reverse()
    .map((m: Data) => {
      const row = element("article", "");
      row.append(
        element(
          "small",
          m.role + " · " + new Date(m.createdAt).toLocaleString(),
        ),
        element("p", m.text ?? m.name ?? "", m.role === "user" ? "user" : ""),
      );
      return row;
    });
  body.append(...rows);
  historyPage = body;
  historyCursor = page.cursor ?? undefined;
  if (snapshot) render(snapshot, current);
  el("timeline").scrollTop = 0;
}
function render(s: Snapshot, current: Session) {
  const write = !s.closed && ["owner", "editor"].includes(s.role);
  el("heading").textContent = s.title;
  el("meta").textContent =
    roles[s.role] +
    " · " +
    s.threads
      .map((t) => t.agentId)
      .filter((v, i, a) => a.indexOf(v) === i)
      .join(", ") +
    " · " +
    s.sequence;
  el("share").hidden = s.role !== "owner" || s.collaborative === false;
  el("copy").hidden = false;
  const launcher = el("placement") as HTMLButtonElement;
  launcher.hidden = s.role !== "owner";
  if (launcher.hidden) {
    placement?.dispose();
    placement = undefined;
  } else placement ??= mountPlacement(launcher, current, mode === "cloud");
  el("compose").hidden = !write;
  const thread = field("thread"),
    previous = thread.value;
  thread.replaceChildren(
    ...s.threads
      .filter((t) => !t.closed)
      .map((t) => new Option(t.threadId, t.threadId)),
  );
  thread.value = s.threads.some((t) => !t.closed && t.threadId === previous)
    ? previous
    : "main";
  el("steer").hidden = !active();
  const timeline = el("timeline");
  const follow =
    timeline.scrollHeight - timeline.scrollTop - timeline.clientHeight < 80;
  if (historyPage) {
    if (historyPage.parentElement === timeline) return;
    const back = action(
      element("button", "返回实时会话", "quiet"),
      async () => {
        browseRequest++;
        historyPage = undefined;
        if (snapshot) render(snapshot, current);
        timeline.scrollTop = timeline.scrollHeight;
      },
    );
    timeline.replaceChildren(back);
    if (historyCursor)
      timeline.append(
        action(element("button", "更早的消息", "quiet"), () =>
          browse(current, historyCursor),
        ),
      );
    timeline.append(historyPage);
    return;
  }
  const entries = s.turns.map((t) => {
    const row = element("article", "");
    const open = ["running", "waiting", "paused", "queued"].includes(t.status);
    if (!open) previews.delete(t.turnId);
    row.append(
      element(
        "small",
        t.subject + " · " + t.threadId + " · " + (states[t.status] ?? t.status),
      ),
      element("p", t.input, "user"),
    );
    for (const item of s.messages ?? []) {
      if (item.turnId === t.turnId && item.role === "user" && item.inputKind)
        row.append(
          element(
            "small",
            (item.subject ? item.subject + " · " : "") + "补充指令",
          ),
          element("p", item.text, "user"),
        );
    }
    for (const item of s.pendingInputs ?? []) {
      if (item.turnId === t.turnId)
        row.append(
          element("small", item.subject + " · 等待 Agent 读取"),
          element("p", item.input, "user"),
        );
    }
    for (const tool of s.tools.filter((x) => x.turnId === t.turnId)) {
      row.append(
        element(
          "div",
          "↳ " +
            tool.name +
            (tool.deviceId ? " · 设备 " + tool.deviceId : "") +
            " · " +
            tool.status,
        ),
      );
      const ask = s.interactions.find(
        (x) => x.executionId === tool.executionId && x.canRespond,
      );
      if (ask?.status === "approval") {
        if (ask.deviceId)
          row.append(
            element(
              "small",
              "将在设备 " + ask.deviceId + " 上执行，结果保存到云端会话。",
            ),
          );
        row.append(element("pre", JSON.stringify(ask.args, null, 2)));
        for (const ok of [true, false])
          row.append(
            action(
              element("button", ok ? "批准" : "拒绝", ok ? "" : "quiet"),
              () =>
                current.approve(t.turnId, ask.interactionId, ok, t.threadId),
            ),
          );
      }
    }
    const output = element(
      "p",
      t.output ?? previews.get(t.turnId)?.text ?? t.reason ?? "",
    );
    output.id = "out-" + t.turnId;
    row.append(output);
    if (open && write)
      row.append(
        action(element("button", "取消任务", "quiet"), () =>
          current.cancel(t.turnId, t.threadId),
        ),
      );
    return row;
  });
  if (s.historyCursor || s.turns.length >= windowSize)
    entries.unshift(
      action(element("button", "按页查看历史消息", "quiet"), () =>
        browse(current),
      ),
    );
  timeline.replaceChildren(...entries);
  if (follow) timeline.scrollTop = timeline.scrollHeight;
}
function clear() {
  subscription?.abort();
  placement?.dispose();
  placement = undefined;
  el("placement").hidden = true;
  session = undefined;
  snapshot = undefined;
  historyPage = undefined;
  historyCursor = undefined;
  previews.clear();
  el("timeline").replaceChildren();
  el("heading").textContent = "选择或新建会话";
  el("members").textContent =
    el("meta").textContent =
    field("input").value =
      "";
  el("share").hidden = el("compose").hidden = el("copy").hidden = true;
}
// A network break can happen between a committed event and its projection.
// Keep the user's draft, but clear the view immediately after a denied read.
async function retrySnapshot(current: Session, signal: AbortSignal) {
  for (;;) {
    try {
      return await current.snapshot(signal, true, windowSize);
    } catch (e) {
      if (
        signal.aborted ||
        (e instanceof Error &&
          "status" in e &&
          Number(e.status) < 500 &&
          Number(e.status) !== 429)
      )
        throw e;
      await delay(600, signal);
    }
  }
}
async function join(id: string) {
  clear();
  const ctrl = (subscription = new AbortController());
  const current = (session = client.open(id));
  history.replaceState(null, "", "#" + encodeURIComponent(id));
  for (const button of el("list").children)
    button.setAttribute(
      "aria-current",
      String((button as HTMLElement).dataset.id === id),
    );
  try {
    for await (const update of current.watch({
      fromSnapshot: true,
      includeMessages: true,
      windowSize,
      preview: true,
      signal: ctrl.signal,
    })) {
      if (ctrl.signal.aborted) return;
      if (update.type === "preview") {
        const { turnId, text, runId, attempt } = update.preview;
        const output = el("out-" + turnId);
        if (
          output &&
          snapshot?.turns.some(
            (t) => t.turnId === turnId && t.status === "running",
          )
        ) {
          const previous = previews.get(turnId);
          const run = runId + "/" + attempt;
          const value = (
            (previous?.run === run ? previous.text : "") + text
          ).slice(-16000);
          previews.set(turnId, { run, text: value });
          output.textContent = value;
        }
        continue;
      }
      if (
        update.type === "committed" &&
        snapshot &&
        BigInt(update.event.seq) <= BigInt(snapshot.sequence)
      )
        continue;
      if (update.type === "snapshot") {
        previews.clear();
        historyPage = undefined;
        historyCursor = undefined;
      }
      const next =
        update.type === "snapshot"
          ? update.snapshot
          : await retrySnapshot(current, ctrl.signal);
      if (ctrl.signal.aborted) return;
      const members =
        next.role === "owner" &&
        next.collaborative !== false &&
        (snapshot?.role !== "owner" ||
          update.type === "snapshot" ||
          update.event.type === "session.members_changed");
      snapshot = next;
      render(next, current);
      if (members) {
        const result = await current.members();
        if (!ctrl.signal.aborted)
          el("members").textContent = result.items
            .map((m: Data) => m.subject + " · " + roles[m.role as Role])
            .join(" / ");
      }
    }
  } catch (error) {
    if (ctrl.signal.aborted) return;
    clear();
    throw error;
  }
}
let directoryGeneration = 0;
async function refresh() {
  const generation = ++directoryGeneration;
  const owner = client;
  const list = el("list");
  list.replaceChildren();
  async function page(after?: string) {
    const result = await owner.list(after);
    if (owner !== client || generation !== directoryGeneration) return;
    list.querySelector("[data-more]")?.remove();
    list.append(
      ...result.items
        .slice()
        .reverse()
        .map((s) => {
          const button = action(element("button", s.title), () =>
            join(s.sessionId),
          );
          button.dataset.id = s.sessionId;
          button.setAttribute(
            "aria-current",
            String(s.sessionId === session?.sessionId),
          );
          return button;
        }),
    );
    if (result.nextCursor) {
      const more = action(
        element("button", "加载更多会话", "quiet"),
        async () => {
          more.setAttribute("disabled", "true");
          try {
            await page(result.nextCursor);
          } finally {
            more.removeAttribute("disabled");
          }
        },
      );
      more.dataset.more = "true";
      list.append(more);
    }
  }
  await page();
}
if (mode === "cloud") {
  field("agent").value = "";
  field("agent").required = false;
  field("agent").placeholder = "Agent ID（默认个人 Agent）";
  el("collaboration").hidden = false;
  field("member").value = "";
  field("member").placeholder = "用户名";
}
form("auth", async () => {
  client = await AgentClient.connect({
    mode,
    endpoint: location.origin,
    token: field("token").value.trim(),
  });
  await refresh();
  field("token").value = "";
  el("login").hidden = true;
  el("app").hidden = false;
  if (location.hash) await join(decodeURIComponent(location.hash.slice(1)));
});
form("create", async () => {
  const created = await client.createSession({
    agentId: field("agent").value.trim() || undefined,
    collaborative: mode === "cloud" && field("shared").checked,
    title: field("title").value,
  });
  field("title").value = "";
  await refresh();
  await join(created.sessionId);
});
form("share", async () => {
  const current = session!;
  await current.share(
    field("member").value,
    field("role").value as Exclude<Role, "owner"> | "revoke",
  );
  const result = await current.members();
  if (session === current)
    el("members").textContent = result.items
      .map((m: Data) => m.subject + " · " + roles[m.role as Role])
      .join(" / ");
});
let sending = false;
async function send(steer: boolean) {
  const current = session,
    input = field("input"),
    text = input.value.trim(),
    turn = active();
  if (!current || sending || !text) return;
  sending = true;
  try {
    if (steer) {
      if (!turn) throw Error("当前任务已结束");
      await current.steer(turn.turnId, text, turn.threadId);
    } else
      await current.submit(text, {
        threadId: field("thread").value,
        expectedPlacementRevision: placement?.revision,
      });
    if (session === current && input.value.trim() === text) input.value = "";
  } finally {
    sending = false;
  }
}
form("compose", () => send(false));
field("thread").onchange = () => {
  el("steer").hidden = !active();
};
action(el("steer"), () => send(true));
action(el("copy"), async () => {
  await navigator.clipboard.writeText(location.href);
});
action(el("reload"), refresh);
el("exit").onclick = () => {
  clear();
  location.replace(location.pathname);
};
