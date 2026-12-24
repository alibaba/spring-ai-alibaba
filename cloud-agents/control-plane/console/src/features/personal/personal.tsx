import { useEffect, useMemo, useRef, useState, type FormEvent } from "react";
import { clearToken, getToken, getUsername, saveToken } from "@/api/auth";
import {
  ArrowUp,
  Settings2,
  Archive,
  SlidersHorizontal,
  ArrowUpRight,
  Bot,
  Check,
  ChevronDown,
  Clipboard,
  CornerDownRight,
  Download,
  Files,
  Layers,
  LoaderCircle,
  LogOut,
  Menu,
  MessageSquare,
  Plus,
  RefreshCw,
  Search,
  Square,
  Terminal,
  X,
} from "lucide-react";
import {
  ManagedAgentClient,
  PERSONAL_AGENT,
  Fault,
  type ManagedAgent,
  type ManagedSnapshot,
  type PersonalDevice,
  type Space,
  type Data,
} from "@agentrt/agent-sdk";
import { AgentSettings, SessionSettings } from "./personal-settings";
import { TaskCenter } from "./task-center";
import { Members, roleNames } from "./session-members";
import "./personal.css";
import { mountPlacement } from "../../../../../../clients/web/src/placement";
import "../../../../../../clients/web/public/placement.css";

function currentAccount(): Account | undefined {
  const token = getToken();
  return token ? { username: getUsername(), token } : undefined;
}
type Account = { username: string; token: string };
const labels: Record<string, string> = {
  running: "执行中",
  queued: "排队中",
  succeeded: "已完成",
  waiting: "等待中",
  canceled: "已取消",
  failed: "执行失败",
  pending: "待执行",
  cancelled: "已取消",
  denied: "已拒绝",
  dispatched: "执行中",
  unknown: "结果待查证",
  approval: "等待审批",
  verification_required: "结果待查证",
  checking: "正在查询原任务",
  retrying: "等待重试",
  workspace_unavailable: "等待工作区上线",
};
const reason = (e: unknown) => (e instanceof Error ? e.message : String(e));
const busy = (status: string) =>
  !["succeeded", "failed", "canceled"].includes(status);
function Mark() {
  return (
    <span className="mark">
      <Layers size={19} />
    </span>
  );
}
function SignIn({ enter }: { enter: (a: Account) => void }) {
  const [error, fail] = useState(""),
    [working, setWorking] = useState(false);
  async function login(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    setWorking(true);
    fail("");
    const form = new FormData(e.currentTarget);
    try {
      const { username, token } = await ManagedAgentClient.login(
        "",
        String(form.get("user")).trim(),
        String(form.get("password")),
      );
      saveToken(token);
      enter({ username, token });
    } catch {
      fail("登录失败，请确认账号、密码和平台连接。");
    } finally {
      setWorking(false);
    }
  }
  return (
    <main className="login">
      <form onSubmit={login}>
        <div className="brand">
          <Mark />
          Agent Runtime
        </div>
        <h1>Personal Agent</h1>
        <p>使用 Managed Agents 账号登录，继续之前的对话。</p>
        <label>
          账号
          <input autoComplete="username" autoFocus required name="user" />
        </label>
        <label>
          密码
          <input
            type="password"
            autoComplete="current-password"
            required
            name="password"
          />
        </label>
        {error && <p role="alert">{error}</p>}
        <button disabled={working} className="primary">
          {working ? "登录中…" : "登录"}
          <ArrowUpRight size={17} />
        </button>
      </form>
    </main>
  );
}
function useDevices(client: ManagedAgentClient, enabled = true) {
  const [list, set] = useState<PersonalDevice[]>(),
    [error, fail] = useState("");
  useEffect(() => {
    if (!enabled) return;
    let alive = true;
    const refresh = async () => {
      try {
        const rows = await client.devices();
        if (alive) {
          set(rows);
          fail("");
        }
      } catch (e) {
        if (alive) fail(reason(e));
      }
    };
    void refresh();
    const timer = setInterval(() => {
      if (!document.hidden) void refresh();
    }, 5000);
    return () => {
      alive = false;
      clearInterval(timer);
    };
  }, [client, enabled]);
  return { list, error };
}
function DeviceSelector({ client }: { client: ManagedAgentClient }) {
  const { list, error } = useDevices(client);
  const [selected, select] = useState(""),
    [issue, fail] = useState("");
  const target = list?.find((d) => d.id === selected);
  return (
    <div className="device-picker">
      <label>
        工具执行位置
        <select
          aria-label="工具执行位置"
          name="device"
          value={selected}
          onChange={(e) => {
            select(e.target.value);
            fail("");
          }}
        >
          <option value="">仅托管环境</option>
          {list?.map((d) => (
            <option key={d.id} value={d.id}>
              托管环境 + {d.name} · {d.online ? "在线" : "离线"}
            </option>
          ))}
          {selected && !target && (
            <option value={selected}>设备已撤销，请重新选择</option>
          )}
        </select>
      </label>
      {target ? (
        <div className="row">
          <small>每次读取均需审批，离线时任务等待设备上线。</small>
          <button
            type="button"
            onClick={async () => {
              if (
                !confirm(
                  "撤销 " +
                    target.name +
                    " 的访问权限？等待该设备的读取将失败。",
                )
              )
                return;
              try {
                await client.revokeDevice(target.id);
                select("");
              } catch (e) {
                fail(reason(e));
              }
            }}
          >
            撤销配对
          </button>
        </div>
      ) : (
        <details>
          <summary>如何连接个人设备</summary>
          <small>
            在设备上登录 CLI，指定一个专用目录，配对后保持进程运行。
          </small>
          <pre>
            tools/managed-native.sh cli device pair laptop --root ./notes{"\n"}
            tools/managed-native.sh cli device run &lt;设备 ID&gt;
          </pre>
        </details>
      )}
      {(error || issue) && <p role="alert">{error || issue}</p>}
    </div>
  );
}
function Chat({
  client,
  id,
  expire,
}: {
  client: ManagedAgentClient;
  id: string;
  expire: () => void;
}) {
  const session = useMemo(() => client.open(id), [client, id]);
  const [state, setState] = useState<ManagedSnapshot>(),
    [connection, connect] = useState("连接中"),
    [draft, edit] = useState("");
  const [error, fail] = useState(""),
    [working, setWorking] = useState(false),
    [steering, steer] = useState("");
  const [files, setFiles] = useState<Data[]>(),
    [copied, copy] = useState(false),
    [retry, reload] = useState(0);
  const [preview, setPreview] = useState<{ turn: string; text: string }>();
  const positionButton = useRef<HTMLButtonElement>(null);
  const position = useRef<ReturnType<typeof mountPlacement> | undefined>(undefined);
  const canLocate = !!state && (!state.collaborative || state.role === "owner");
  useEffect(() => {
    if (!canLocate || !positionButton.current) return;
    const panel = mountPlacement(positionButton.current, session, true);
    position.current = panel;
    return () => {
      panel.dispose();
      position.current = undefined;
    };
  }, [session, canLocate]);
  const scroller = useRef<HTMLDivElement>(null),
    bottom = useRef(true),
    request = useRef(crypto.randomUUID());
  const accept = (snapshot: ManagedSnapshot) =>
    setState((old) =>
      !old || BigInt(snapshot.sequence) >= BigInt(old.sequence)
        ? snapshot
        : old,
    );
  function problem(e: unknown) {
    if (e instanceof Fault && e.status === 401) expire();
    if (e instanceof Fault && [403, 404].includes(e.status)) {
      setState(undefined);
      setFiles(undefined);
    }
    fail(reason(e));
  }
  useEffect(() => {
    // A disconnected tab may retain a half-open SSE connection indefinitely.
    const resume = () => {
      fail("");
      reload((n) => n + 1);
    };
    const offline = () => connect("离线");
    window.addEventListener("online", resume);
    window.addEventListener("offline", offline);
    return () => {
      window.removeEventListener("online", resume);
      window.removeEventListener("offline", offline);
    };
  }, []);
  useEffect(() => {
    const abort = new AbortController(),
      { signal } = abort;
    async function sync() {
      const { snapshot } = await session.bootstrap(signal);
      if (signal.aborted) return;
      accept(snapshot);
      let covered = BigInt(snapshot.sequence);
      for await (const event of session.watch({
        signal,
        cursor: snapshot.cursor,
        sequence: snapshot.sequence,
        preview: true,
        onConnection: (s) =>
          connect(s === "connected" ? "实时同步" : "正在重连"),
      })) {
        if (signal.aborted) return;
        if (event.type === "preview") {
          const v = event.preview;
          setPreview((old) => ({
            turn: v.turnId,
            text:
              (old && old.turn === v.turnId && v.type !== "message.started"
                ? old.text
                : "") + (v.data?.text ?? ""),
          }));
          continue;
        }
        if (
          event.type === "committed" &&
          BigInt(event.event.sequence) <= covered
        )
          continue;
        const next =
          event.type === "snapshot"
            ? event.snapshot
            : await session.snapshot(signal);
        covered = BigInt(next.sequence);
        accept(next);
        setPreview((old) =>
          next.turns.some((t) => t.turnId === old?.turn && busy(t.status))
            ? old
            : undefined,
        );
      }
    }
    void sync().catch((e) => {
      if (!signal.aborted) {
        if (e instanceof TypeError) {
          connect("正在重连");
          setTimeout(() => {
            if (!signal.aborted) reload((n) => n + 1);
          }, 1200);
        } else {
          problem(e);
          connect("已断开");
        }
      }
    });
    return () => abort.abort();
  }, [session, retry]);
  useEffect(() => {
    const panel = scroller.current;
    if (panel && bottom.current) panel.scrollTop = panel.scrollHeight;
  }, [state, preview]);
  const canSubmit =
    state &&
    (!state.collaborative ||
      state.role === "owner" ||
      state.role === "contributor");
  const canApprove =
    state &&
    (!state.collaborative ||
      state.role === "owner" ||
      state.role === "approver");
  const devices = useDevices(client, !!state?.deviceId);
  const device = devices.list?.find((d) => d.id === state?.deviceId);
  const active = state?.turns.find(
    (t) => busy(t.status) && t.status !== "queued",
  );
  const waitingForDevice =
    active &&
    state?.tools.some(
      (tool) =>
        tool.turnId === active.turnId &&
        (tool.toolRecovery?.state === "workspace_unavailable" ||
          (tool.name === "device_read_file" && !tool.toolRecovery &&
            ["running", "dispatched"].includes(tool.status))),
    );
  const target = active?.turnId === steering ? steering : "";
  async function act(action: () => Promise<unknown>) {
    if (working) return;
    setWorking(true);
    fail("");
    try {
      await action();
      accept(await session.snapshot());
    } catch (e) {
      problem(e);
      if (e instanceof Fault && e.status === 409) reload((n) => n + 1);
    } finally {
      setWorking(false);
    }
  }
  async function send() {
    const input = draft.trim();
    if (!input) return;
    await act(async () => {
      if (steering && !target) {
        steer("");
        request.current = crypto.randomUUID();
        throw Error("当前任务已结束。再次发送将作为新问题。");
      }
      if (target) await session.steer(target, input, request.current);
      else await session.submit(input, {
        requestId: request.current,
        expectedPlacementRevision: position.current?.revision,
      });
      edit("");
      steer("");
      bottom.current = true;
      request.current = crypto.randomUUID();
    });
  }
  return (
    <>
      <div className="sessionbar">
        <span>
          <i className={connection === "实时同步" ? "online" : ""} />
          {connection}
          {state && " · v" + state.version}
        </span>
        {canLocate && <button ref={positionButton}>执行位置</button>}
        <button
          title="重新同步"
          onClick={() => {
            fail("");
            reload((n) => n + 1);
          }}
        >
          <RefreshCw size={15} />
        </button>
        <button
          disabled={working}
          onClick={() =>
            void act(async () => {
              const link = new URL(location.href);
              if (state?.collaborative) {
                link.searchParams.delete("namespace");
                link.searchParams.delete("tenant");
              }
              await navigator.clipboard.writeText(link.href);
              copy(true);
              setTimeout(() => copy(false), 2000);
            })
          }
        >
          <Clipboard size={15} />
          {copied ? "已复制" : "复制链接"}
        </button>
        {state && !state.collaborative && (
          <button
            disabled={working}
            onClick={() =>
              void act(async () =>
                setFiles(files ? undefined : await session.allArtifacts()),
              )
            }
          >
            <Files size={16} />
            产物
          </button>
        )}
      </div>
      {state?.role && <Members session={session} role={state.role} />}
      {state?.deviceId && (
        <div className="device-status">
          <b>{device?.name ?? "个人设备"}</b> ·{" "}
          {devices.error
            ? "状态不可用"
            : !devices.list
              ? "正在连接"
              : !device
                ? "配对已撤销"
                : device.online
                  ? "在线"
                  : "离线"}
          {waitingForDevice && !!device?.pending && (
            <span>
              {" "}
              · {device.online ? "正在等待设备返回结果" : "等待设备上线"}
            </span>
          )}
        </div>
      )}
      {files && (
        <div className="tray">
          {files.length === 0
            ? "暂无已发布的产物"
            : files.map((f) => (
                <button
                  key={f.id}
                  disabled={working}
                  onClick={() =>
                    void act(async () => {
                      const file = await session.download(f.fileId);
                      const link = document.createElement("a");
                      link.href = URL.createObjectURL(
                        new Blob([
                          Uint8Array.from(atob(file.base64), (c) =>
                            c.charCodeAt(0),
                          ),
                        ]),
                      );
                      link.download = file.name;
                      link.click();
                      setTimeout(() => URL.revokeObjectURL(link.href), 5000);
                    })
                  }
                >
                  <Download size={16} />
                  {f.name || f.fileId}
                </button>
              ))}
        </div>
      )}
      <div
        className="timeline"
        ref={scroller}
        onScroll={(e) => {
          const el = e.currentTarget;
          bottom.current =
            el.scrollHeight - el.clientHeight - el.scrollTop < 100;
        }}
      >
        <div className="column">
          {state?.threads.map(({ threadId, observable }) => observable && observable.version > 0 && (
            <details key={threadId}>
              <summary>共享进度 · {threadId} · v{observable.version}</summary>
              <pre>{JSON.stringify(observable.value, null, 2)}</pre>
            </details>
          ))}
          {state && !state.turns.length && (
            <div className="blank">
              <Mark />
              <h2>想从哪里开始？</h2>
              <p>
                {state?.role && !canSubmit
                  ? "共享成员发起任务后，进展会显示在这里。"
                  : "发起任务后，可以在其他终端继续查看和操作。"}
              </p>
            </div>
          )}
          {state?.turns.map((t) => (
            <article key={t.turnId} data-turn={t.turnId}>
              {t.author && (
                <small className="turn-author">
                  {t.author.username}
                  {t.author.channel && " · " + t.author.channel}
                </small>
              )}
              <div className="prompt">{t.input}</div>
              <div className="row">
                <Bot size={19} />
                <b>Agent</b>
                <small>
                  {state.interactions.some((i) => i.turnId === t.turnId)
                    ? "等待审批"
                    : (labels[t.status] ?? t.status)}
                </small>
                {t.threadId !== "main" && <small>{t.threadId}</small>}
                {!state.collaborative &&
                  t.status === "queued" &&
                  active &&
                  t.threadId === active.threadId && (
                    <button
                      disabled={working}
                      onClick={() =>
                        void act(() =>
                          session.convertQueuedToSteer(
                            t.turnId,
                            active.turnId,
                            t.inputRevision,
                          ),
                        )
                      }
                    >
                      <CornerDownRight size={14} />
                      改为补充指令
                    </button>
                  )}
                {t.waiting && t.status === "waiting" && (
                  <small>
                    {String(
                      t.waiting.reason ?? t.waiting.type ?? "等待外部结果",
                    )}
                  </small>
                )}
                {(!state.collaborative || state.role === "owner") &&
                  busy(t.status) && (
                    <button
                      disabled={working || t.cancellationRequested}
                      onClick={() => void act(() => session.cancel(t.turnId))}
                    >
                      <Square size={12} />
                      取消任务
                    </button>
                  )}
              </div>
              {state.notes
                .filter((n) => n.turnId === t.turnId)
                .map((n) => (
                  <div key={n.id} className="note">
                    补充指令 · {n.text}
                  </div>
                ))}
              {state.tools
                .filter((tool) => tool.turnId === t.turnId)
                .map((tool) => (
                  <details key={tool.executionId}>
                    <summary>
                      <Terminal size={15} />
                      {tool.name}
                      {tool.deviceId && <small>设备 · {tool.deviceId}</small>}
                      <small>{labels[tool.toolRecovery?.state ?? tool.status] ?? tool.status}</small>
                      <ChevronDown size={14} />
                    </summary>
                    <pre>
                      {tool.toolRecovery?.state === "verification_required" && "工具可能已执行，请先核对原任务的结果，避免重复操作。\n"}
                      {tool.toolRecovery?.state === "checking" && "暂时无法查询进度，正在重试查询。\n"}
                      {"执行 ID " + tool.executionId + "\n"}
                      {JSON.stringify(tool.args, null, 2)}
                      {tool.result && "\n" + tool.result}
                    </pre>
                  </details>
                ))}
              {state.interactions
                .filter((i) => i.turnId === t.turnId)
                .map((i) => (
                  <div className="approval" key={i.interactionId}>
                    <strong>允许执行 {i.name} 吗？</strong>
                    {i.deviceId && (
                      <p>此操作将在设备 {i.deviceId} 的工作区执行，结果会保存到云端会话。</p>
                    )}
                    {i.name === "device_read_file" && (
                      <p>
                        批准后，{device?.name ?? "已配对的设备"}{" "}
                        将把指定文件的内容发回托管会话，供模型读取。
                      </p>
                    )}
                    <pre>{JSON.stringify(i.args, null, 2)}</pre>
                    {canApprove && i.canRespond ? (
                      <div className="row">
                        <button
                          disabled={working}
                          className="primary"
                          onClick={() =>
                            void act(() =>
                              session.approve(t.turnId, i.interactionId, true),
                            )
                          }
                        >
                          <Check size={15} />
                          允许一次
                        </button>
                        <button
                          disabled={working}
                          onClick={() =>
                            void act(() =>
                              session.approve(t.turnId, i.interactionId, false),
                            )
                          }
                        >
                          拒绝
                        </button>
                      </div>
                    ) : (
                      <small>等待有权限的成员审批</small>
                    )}
                  </div>
                ))}
              <div className="answer">
                {t.output || (preview?.turn === t.turnId ? preview.text : "")}
              </div>
              {t.error != null && (
                <p role="alert">
                  {typeof t.error === "string"
                    ? t.error
                    : JSON.stringify(t.error)}
                </p>
              )}
            </article>
          ))}
        </div>
      </div>
      <div className="bottom column">
        {error && <p role="alert">{error}</p>}
        {canSubmit && active && (
          <button
            className="steer"
            aria-pressed={!!target}
            onClick={() => {
              steer(target ? "" : active.turnId);
              request.current = crypto.randomUUID();
            }}
          >
            <CornerDownRight size={16} />
            {target ? "已切换到补充指令，点击改为排队" : "给当前任务补充指令"}
          </button>
        )}
        {canSubmit && (
          <form
            className="composer"
            onSubmit={(e) => {
              e.preventDefault();
              void send();
            }}
          >
            <textarea
              rows={2}
              aria-label="消息"
              value={draft}
              disabled={working || state?.lifecycle !== "active"}
              onChange={(e) => {
                edit(e.target.value);
                request.current = crypto.randomUUID();
              }}
              placeholder={
                target
                  ? "补充当前任务的要求…"
                  : active
                    ? "发送新问题，排在当前任务之后…"
                    : "给 Agent 发消息…"
              }
              onKeyDown={(e) => {
                if (
                  !e.nativeEvent.isComposing &&
                  e.key === "Enter" &&
                  !e.shiftKey
                ) {
                  e.preventDefault();
                  void send();
                }
              }}
            />
            <button
              className="primary"
              aria-label="发送"
              disabled={
                working || !draft.trim() || state?.lifecycle !== "active"
              }
            >
              {working ? <LoaderCircle size={18} /> : <ArrowUp size={18} />}
            </button>
          </form>
        )}
        <small>
          {state?.role && !canSubmit
            ? roleNames[state.role] +
              " · " +
              (canApprove ? "可以查看对话并处理审批" : "可以查看对话和任务进展")
            : state?.lifecycle === "archived"
              ? "已归档 · 在会话管理中恢复后可继续"
              : "Enter 发送 · Shift + Enter 换行"}
        </small>
      </div>
    </>
  );
}
type Entry = Awaited<ReturnType<ManagedAgentClient["recent"]>>["items"][number];
function Workspace({
  client,
  spaces,
  space,
  change,
  leave,
  username,
}: {
  client: ManagedAgentClient;
  spaces: Space[];
  space: Space;
  change: (n: Space) => void;
  leave: () => void;
  username: string;
}) {
  const [agents, setAgents] = useState<ManagedAgent[]>([]),
    [sessions, setSessions] = useState<Entry[]>([]);
  const [id, select] = useState(
    new URLSearchParams(location.search).get("session") || "",
  );
  const [agent, pick] = useState(""),
    [search, filter] = useState(""),
    [loading, setLoading] = useState(true),
    [menu, open] = useState(false);
  const [error, fail] = useState(""),
    [creating, create] = useState(false);
  const [panel, show] = useState<"session" | "agent">();
  const [archived, archive] = useState(false),
    [revision, bump] = useState(0);
  const personal = agents.find((a) => a.agentKey === PERSONAL_AGENT);
  const selected =
    agents.find((a) => a.id === agent)?.id || personal?.id || agents[0]?.id;
  const [shared, setShared] = useState(false);
  const [inbound, setInbound] = useState(false);
  const [onlyUnread, setUnread] = useState(false);
  const [pages, setPages] = useState<string[]>([]);
  const [next, setNext] = useState<string>();
  const queryKey = JSON.stringify([search, archived, inbound, onlyUnread]);
  const seq = useRef(0);
  const [pinned, pin] = useState<Entry>();
  const current =
    sessions.find((s) => s.sessionId === id) ??
    (pinned?.sessionId === id ? pinned : undefined);
  const agentName = (value: string) =>
    agents.find((a) => a.id === value)?.displayName ?? "Agent";
  const refresh = async () => {
    const request = ++seq.current;
    const [catalog, page] = await Promise.all([
      client.agents(),
      client.recent({
        q: search,
        lifecycle: archived ? "archived" : "active",
        sharedOnly: inbound,
        filter: onlyUnread ? "unread" : "all",
        after: pages.at(-1),
        limit: 30,
      }),
    ]);
    // A deep link may point outside the current page. Always check access
    // directly, without scanning pages to find the selected session.
    const v =
      id && !page.items.some((s) => s.sessionId === id)
        ? await client
            .open(id)
            .view()
            .catch(() => undefined)
        : undefined;
    if (request !== seq.current) return;
    pin(
      v
        ? {
            sessionId: v.id,
            agentId: v.agentId,
            title: v.metadata.title || v.id,
            version: v.resource.agentVersion ?? 0,
            createdAt: v.createdAt,
            updatedAt: v.createdAt,
            role: v.role,
            collaborative: v.collaborative,
            teamwork: v.teamwork,
            lifecycle: v.lifecycle,
            unread: false,
            unreadCount: 0,
          }
        : undefined,
    );
    setAgents(catalog);
    setNext(page.nextCursor);
    setSessions(page.items);
    fail("");
  };
  useEffect(() => {
    setPages((p) => (p.length ? [] : p));
    setNext(undefined);
  }, [queryKey]);
  useEffect(() => {
    const sync = () =>
      void refresh()
        .catch((e) => {
          if (e.status === 401) leave();
          else fail(reason(e));
        })
        .finally(() => setLoading(false));
    const start = window.setTimeout(sync, search ? 220 : 0);
    const timer = setInterval(() => {
      if (!document.hidden) sync();
    }, 15000);
    window.addEventListener("focus", sync);
    return () => {
      seq.current++;
      clearTimeout(start);
      clearInterval(timer);
      window.removeEventListener("focus", sync);
    };
  }, [client, queryKey, pages, id]);
  function choose(value: string) {
    const url = new URL(location.href);
    url.search = new URLSearchParams({
      tenant: space.tenant,
      namespace: space.name,
      ...(value ? { session: value } : {}),
    }).toString();
    history.replaceState(null, "", url);
    select(value);
    open(false);
  }
  async function init() {
    create(true);
    try {
      const { agent } = await client.ensurePersonalAgent();
      pick(agent.id);
      await refresh();
      show("agent");
    } catch (e) {
      fail(reason(e));
    } finally {
      create(false);
    }
  }
  async function start(e: FormEvent<HTMLFormElement>) {
    e.preventDefault();
    create(true);
    fail("");
    const data = new FormData(e.currentTarget);
    try {
      const s = await client.createSession({
        agentId: String(data.get("agent")),
        title: String(data.get("title")).trim() || "新对话",
        version: Number(data.get("version")) || undefined,
        collaborative: shared || undefined,
        teamwork: (shared && data.has("teamwork")) || undefined,
        deviceId: String(data.get("device") || "") || undefined,
        environmentId: String(data.get("environment") || "") || undefined,
      });
      archive(false);
      choose(s.sessionId);
      setShared(false);
      await refresh();
    } catch (e) {
      fail(reason(e));
    } finally {
      create(false);
    }
  }
  return (
    <div className={"shell" + (menu ? " open" : "")}>
      {menu && (
        <button
          className="shade"
          aria-label="关闭侧栏"
          onClick={() => open(false)}
        />
      )}
      <aside>
        <div className="brand">
          <Mark />
          Personal Agent
          <button className="mobile" onClick={() => open(false)}>
            <X size={16} />
          </button>
        </div>
        <select
          aria-label="工作空间"
          value={JSON.stringify([space.tenant, space.name])}
          onChange={(e) => change(spaces[e.target.selectedIndex])}
        >
          {spaces.map((s) => (
            <option
              key={s.tenant + "/" + s.name}
              value={JSON.stringify([s.tenant, s.name])}
            >
              {s.kind === "personal" ? "个人空间" : s.displayName} · {s.tenant}
            </option>
          ))}
        </select>
        <button className="primary" onClick={() => choose("")}>
          <Plus size={17} />
          新建会话
        </button>
        <TaskCenter
          client={client}
          sessions={
            current && !sessions.includes(current)
              ? [current, ...sessions]
              : sessions
          }
          id={id}
          choose={choose}
        />
        <label className="search">
          <Search size={16} />
          <input
            placeholder="搜索会话"
            value={search}
            onChange={(e) => filter(e.target.value)}
          />
        </label>
        <div className="row">
          <small>{archived ? "已归档" : "最近会话"}</small>
          <button aria-pressed={inbound} onClick={() => setInbound(!inbound)}>
            {inbound ? "显示全部" : "与我共享"}
          </button>
          <button
            title={archived ? "显示最近会话" : "显示已归档会话"}
            aria-pressed={archived}
            onClick={() => archive(!archived)}
          >
            <Archive size={14} />
            {archived ? "返回" : "归档"}
          </button>
          <button
            aria-pressed={onlyUnread}
            onClick={() => setUnread(!onlyUnread)}
          >
            {onlyUnread ? "全部消息" : "未读"}
          </button>
          <button
            title="刷新会话"
            onClick={() => void refresh().catch((e) => fail(reason(e)))}
          >
            <RefreshCw size={14} />
          </button>
        </div>
        <nav>
          {sessions.map((s) => (
            <button
              key={s.sessionId}
              aria-current={id === s.sessionId}
              onClick={() => choose(s.sessionId)}
            >
              <MessageSquare size={16} />
              <span>
                {s.title}
                <small>
                  {s.unread && <b>{s.unreadCount} 未读 · </b>}
                  {s.role
                    ? "共享 · " + roleNames[s.role]
                    : agentName(s.agentId) + " · v" + s.version}
                </small>
              </span>
            </button>
          ))}
          {!loading &&
            !sessions.some(
              (s) => s.lifecycle === (archived ? "archived" : "active"),
            ) && (
              <p>{archived ? "还没有已归档的会话" : "这个空间还没有会话"}</p>
            )}
        </nav>
        {(pages.length > 0 || next) && (
          <div className="row">
            {pages.length > 0 && (
              <button onClick={() => setPages((p) => p.slice(0, -1))}>
                上一页
              </button>
            )}
            {next && (
              <button onClick={() => setPages((p) => [...p, next])}>
                下一页
              </button>
            )}
          </div>
        )}
        <footer>
          <span>{username}</span>
          <a href="/" title="Managed Agents">
            控制台
          </a>
          <button
            title="退出登录"
            onClick={() => {
              void client.logout().catch(() => {});
              leave();
            }}
          >
            <LogOut size={17} />
          </button>
        </footer>
      </aside>
      <main className="work">
        <header>
          <button
            aria-label="会话列表"
            className="mobile"
            onClick={() => open(true)}
          >
            <Menu size={18} />
          </button>
          <b>{id ? (current?.title ?? "会话") : "新建会话"}</b>
          {current && <small>{agentName(current.agentId)}</small>}
          <div className="actions">
            {!current?.collaborative && (id ? current?.agentId : selected) && (
              <button
                title="Agent 设置"
                aria-label="Agent 设置"
                onClick={() => show("agent")}
              >
                <Settings2 size={17} />
                <span>Agent 设置</span>
              </button>
            )}
            {id && current && !current.collaborative && (
              <button
                title="会话管理"
                aria-label="会话管理"
                onClick={() => show("session")}
              >
                <SlidersHorizontal size={17} />
                <span>会话管理</span>
              </button>
            )}
          </div>
        </header>
        {error && <p role="alert">{error}</p>}
        {id ? (
          <Chat
            key={id + ":" + revision}
            id={id}
            client={client}
            expire={leave}
          />
        ) : (
          <div className="new">
            <form onSubmit={start}>
              <Mark />
              <h1>开始一段对话</h1>
              {loading ? (
                <p>正在获取 Agent…</p>
              ) : agents.length ? (
                <>
                  <label>
                    Agent
                    <select
                      aria-label="Agent"
                      name="agent"
                      value={selected}
                      onChange={(e) => pick(e.target.value)}
                    >
                      {agents.map((a) => (
                        <option value={a.id} key={a.id}>
                          {a.displayName}
                        </option>
                      ))}
                    </select>
                  </label>
                  <label>
                    会话标题
                    <input name="title" placeholder="新对话" maxLength={160} />
                  </label>
                  {space.kind === "personal" && (
                    <>
                      <label className="shared-choice">
                        <input
                          type="checkbox"
                          checked={shared}
                          onChange={(e) => setShared(e.target.checked)}
                        />
                        创建共享会话
                      </label>
                      {shared ? (
                        <>
                          <small>
                            默认仅共享讨论和确认。个人记忆、工具、凭据和设备保持私有。
                          </small>
                          <label className="shared-choice">
                            <input type="checkbox" name="teamwork" />
                            启用已发布的团队任务
                          </label>
                          <small>
                            仅加载 team.json
                            声明的知识和角色。经审批后可在所有者的空间创建工单。
                          </small>
                        </>
                      ) : (
                        <DeviceSelector client={client} />
                      )}
                    </>
                  )}
                  {!shared && (
                    <SessionOptions
                      key={selected}
                      client={client}
                      agent={selected}
                    />
                  )}
                  <button className="primary" disabled={creating}>
                    创建会话
                    <ArrowUpRight size={16} />
                  </button>
                </>
              ) : space.kind === "personal" ? (
                <p>创建专属 Agent，自动准备独立记忆库、工作区和执行环境。</p>
              ) : (
                <p>当前空间还没有可用的 Agent，请在控制台创建。</p>
              )}
              {!loading && !personal && space.kind === "personal" && (
                <button
                  type="button"
                  disabled={creating}
                  className={agents.length ? "" : "primary"}
                  onClick={init}
                >
                  <Plus size={16} />
                  创建个人 Agent
                </button>
              )}
              <a
                href={
                  "/agent-center/agents?" +
                  new URLSearchParams({
                    tenant: space.tenant,
                    namespace: space.name,
                  })
                }
              >
                管理 Agent <ArrowUpRight size={14} />
              </a>
            </form>
          </div>
        )}
      </main>
      {panel === "agent" && (current?.agentId || selected) && (
        <AgentSettings
          id={current?.agentId || selected}
          client={client}
          refresh={refresh}
          close={() => show(undefined)}
        />
      )}
      {panel === "session" && id && (
        <SessionSettings
          session={client.open(id)}
          open={async (next) => {
            await refresh();
            archive(false);
            choose(next);
            bump((n) => n + 1);
            show(undefined);
          }}
          close={() => show(undefined)}
        />
      )}
    </div>
  );
}
function SessionOptions({
  client,
  agent,
}: {
  client: ManagedAgentClient;
  agent: string;
}) {
  const [versions, set] = useState<number[]>(),
    [env, load] = useState<{ id: string; name: string }[]>([]),
    [error, fail] = useState("");
  return (
    <details
      onToggle={(e) => {
        if (e.currentTarget.open && !versions)
          void Promise.all([client.agentVersions(agent), client.environments()])
            .then(([v, items]) => {
              set(v.versions.map((r) => r.version));
              load(items);
            })
            .catch((e) => fail(reason(e)));
      }}
    >
      <summary>版本与执行环境</summary>
      {error && <p role="alert">{error}</p>}
      <label>
        Agent 版本
        <select name="version">
          <option value="">当前版本</option>
          {versions?.map((v) => (
            <option key={v} value={v}>
              v{v}
            </option>
          ))}
        </select>
      </label>
      <label>
        执行环境
        <select name="environment">
          <option value="">Agent 默认环境</option>
          {env.map((e) => (
            <option key={e.id} value={e.id}>
              {e.name}
            </option>
          ))}
        </select>
      </label>
    </details>
  );
}
export default function PersonalAgent() {
  const [account, enter] = useState<Account | undefined>(currentAccount);
  useEffect(() => {
    // Never keep rendering one account's conversation after the console switches identity.
    const syncAccount = () => {
      if ((getToken() || undefined) !== account?.token) location.reload();
    };
    window.addEventListener("storage", syncAccount);
    return () => window.removeEventListener("storage", syncAccount);
  }, [account]);
  const [spaces, setSpaces] = useState<Space[]>([]),
    [space, select] = useState<Space>(),
    [error, fail] = useState("");
  const client = useMemo(
    () =>
      space && account
        ? new ManagedAgentClient("", account.token, space)
        : undefined,
    [account, space],
  );
  function leave() {
    if (getToken() === account?.token) clearToken();
    enter(undefined);
    select(undefined);
    setSpaces([]);
    fail("");
    history.replaceState(null, "", location.pathname);
  }
  useEffect(() => {
    if (!account) return;
    let alive = true;
    ManagedAgentClient.spaces("", account.token)
      .then((items) => {
        if (!alive) return;
        const params = new URLSearchParams(location.search);
        const current = items.find((item) =>
          params.has("namespace")
            ? item.name === params.get("namespace") &&
              item.tenant === params.get("tenant")
            : item.kind === "personal",
        );
        setSpaces(items);
        select(current);
      })
      .catch((e) => {
        if (alive) {
          if (e.status === 401) leave();
          else fail(reason(e));
        }
      });
    return () => {
      alive = false;
    };
  }, [account]);
  if (!account) return <SignIn enter={enter} />;
  const change = (item: Space) => {
    history.replaceState(
      null,
      "",
      location.pathname +
        "?" +
        new URLSearchParams({ tenant: item.tenant, namespace: item.name }),
    );
    select(item);
  };
  if (!space || !client)
    return (
      <main className="login">
        <div>
          <h2>{error || "选择工作空间"}</h2>
          {spaces.map((s) => (
            <button key={s.name} onClick={() => change(s)}>
              {s.displayName}
            </button>
          ))}
          <button onClick={leave}>返回登录</button>
        </div>
      </main>
    );
  return (
    <Workspace
      key={space.tenant + "/" + space.name}
      {...{ client, spaces, space, change, leave }}
      username={account.username}
    />
  );
}
