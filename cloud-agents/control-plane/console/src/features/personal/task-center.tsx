import { useEffect, useMemo, useRef, useState } from "react";
import { createPortal } from "react-dom";
import { Bell, GitFork, ArrowUpRight, Clock3 } from "lucide-react";
import type {
  ManagedAgentClient,
  TeamDecision,
  ManagedTask,
  ManagedSession,
  ManagedNotice,
  TaskTree,
  ManagedTrigger,
} from "@agentrt/agent-sdk";
import { Window, type Action } from "./personal-settings";
import "./tasks.css";

const labels: Record<string, string> = {
  QUEUED: "排队中",
  RUNNING: "执行中",
  WAITING: "等待中",
  PAUSING: "暂停中",
  PAUSED: "已暂停",
  CANCELLING: "取消中",
  CANCELLED: "已取消",
  FAILED: "失败",
  SUCCEEDED: "已完成",
  CONVERTED: "已转为补充指令",
};
const finished = (status: string) =>
  ["SUCCEEDED", "FAILED", "CANCELLED", "CONVERTED"].includes(status);
const short = (id: string) => id.replace(/^turn_/, "").slice(0, 8);
const reason = (e: unknown) => (e instanceof Error ? e.message : String(e));
type Entries = {
  sessionId: string;
  title?: string;
  collaborative?: boolean;
  teamwork?: boolean;
  role?: string;
}[];
type Feed = Awaited<ReturnType<ManagedAgentClient["inboxPage"]>>;
const isPending = (n: ManagedNotice) => !!(n.interactionId || n.reason);
type Business = Awaited<ReturnType<ManagedAgentClient["businessInbox"]>>;
function Pager({
  history,
  next,
  move,
}: {
  history: string[];
  next?: string;
  move: (v: string[]) => void;
}) {
  return (
    <div className="row">
      {history.length > 0 && (
        <button onClick={() => move(history.slice(0, -1))}>上一页</button>
      )}
      {next && <button onClick={() => move([...history, next])}>下一页</button>}
    </div>
  );
}
function Deliveries({
  session,
  act,
}: {
  session: ManagedSession;
  act: Action;
}) {
  const [pages, move] = useState<string[]>([]);
  const [data, set] =
    useState<Awaited<ReturnType<ManagedSession["deliveries"]>>>();
  const [error, fail] = useState("");
  const [rev, bump] = useState(0);
  useEffect(() => {
    let active = true;
    const refresh = () =>
      session
        .deliveries(pages.at(-1))
        .then((v) => {
          if (active) {
            set(v);
            fail("");
          }
        })
        .catch((e) => {
          if (active) {
            set(undefined);
            fail(reason(e));
          }
        });
    void refresh();
    const timer = setInterval(refresh, 4000);
    return () => {
      active = false;
      clearInterval(timer);
    };
  }, [session, pages, rev]);
  return (
    <div className="stack">
      <p>只向原渠道发送任务状态和受权限保护的链接。重新投递不会重跑任务。</p>
      {error && <p role="alert">{error}</p>}
      {data && !data.items.length && <p>当前页没有投递记录</p>}
      {data?.items.map((d) => (
        <div className="row" key={d.id}>
          <strong>
            {d.channel} · {short(d.runId)}
          </strong>
          <span>
            {
              {
                WAITING: "等待任务结束",
                RETRY: "等待重试",
                FAILED: "投递失败",
                LEASED: "投递中",
                DELIVERED: "已送达",
                SUPPRESSED: "已停发",
                UNCERTAIN: "需核实回执",
              }[d.state]
            }{" "}
            · {d.attempts} 次
          </span>
          {d.receipt && <small>回执 {d.receipt}</small>}
          {["FAILED", "UNCERTAIN"].includes(d.state) && (
            <button
              onClick={() => {
                if (confirm("请先在渠道核实未送达。确认重新投递？"))
                  act(async () => {
                    await session.retryDelivery(d);
                    bump((n) => n + 1);
                  });
              }}
            >
              重新投递
            </button>
          )}
        </div>
      ))}
      <Pager history={pages} next={data?.nextCursor} move={move} />
    </div>
  );
}

export function TaskCenter({
  client,
  sessions,
  id,
  choose,
}: {
  client: ManagedAgentClient;
  sessions: Entries;
  id: string;
  choose: (id: string) => void;
}) {
  const [feed, put] = useState<Feed>(),
    [error, fail] = useState(""),
    [rev, bump] = useState(0);
  const run = new URLSearchParams(location.search).get("run") || "";
  const [opened, open] = useState(id && run ? "任务树" : ""),
    [focus, setFocus] = useState(run);
  const [pendingPages, paginatePending] = useState<string[]>([]);
  const [noticePages, paginateNotices] = useState<string[]>([]);
  const [businessPages, paginateBusiness] = useState<string[]>([]);
  const [business, setBusiness] = useState<Business>();
  const [businessError, report] = useState("");
  const [pendingNext, more] = useState<string>();
  const scope = new URLSearchParams({
    tenant: client.space.tenant,
    namespace: client.space.name,
  });
  useEffect(() => {
    if (!opened) return;
    const controller = new AbortController();
    const refresh = () =>
      client
        .businessInbox(
          { cursor: businessPages.at(-1), limit: 20 },
          controller.signal,
        )
        .then((v) => {
          if (!controller.signal.aborted) {
            setBusiness(v);
            report("");
          }
        })
        .catch((e) => {
          if (!controller.signal.aborted) {
            setBusiness(undefined);
            report(reason(e));
          }
        });
    void refresh();
    const timer = setInterval(refresh, 8000);
    return () => {
      controller.abort();
      clearInterval(timer);
    };
  }, [client, opened, businessPages]);
  const seen = useRef(new Set<string>());
  const [alert, announce] = useState<ManagedNotice>();
  const current = sessions.find((s) => s.sessionId === id);
  const session = useMemo(
    () => (id ? client.open(id) : undefined),
    [id, client],
  );
  useEffect(() => {
    const controller = new AbortController();
    let timer: number;
    async function refresh() {
      try {
        const [actions, notices] = await Promise.all([
          client.inboxPage(
            { filter: "pending", limit: 30, after: pendingPages.at(-1) },
            controller.signal,
          ),
          client.inboxPage(
            { filter: "notifications", limit: 30, after: noticePages.at(-1) },
            controller.signal,
          ),
        ]);
        const next = {
          ...notices,
          items: [
            ...actions.items,
            ...notices.items.filter(
              (n) => !actions.items.some((a) => a.id === n.id),
            ),
          ],
        };
        if (controller.signal.aborted) return;
        const fresh = next.items.filter(
          (n) => n.unread && !seen.current.has(n.id),
        );
        if (next.notifications && fresh.length && seen.current.size && !opened)
          announce(fresh[0]);
        seen.current = new Set(["ready", ...next.items.map((n) => n.id)]);
        more(actions.nextCursor);
        put(next);
        fail("");
      } catch (e) {
        if (!controller.signal.aborted) {
          fail(reason(e));
          put(undefined);
          announce(undefined);
        }
      }
      if (!controller.signal.aborted)
        timer = window.setTimeout(refresh, opened ? 2200 : 8000);
    }
    void refresh();
    const wake = () => bump((n) => n + 1);
    window.addEventListener("focus", wake);
    return () => {
      window.clearTimeout(timer);
      window.removeEventListener("focus", wake);
      controller.abort();
    };
  }, [client, rev, opened, id, pendingPages, noticePages]);
  useEffect(() => {
    if (alert) {
      const timer = setTimeout(() => announce(undefined), 6000);
      return () => clearTimeout(timer);
    }
  }, [alert]);
  const pending = feed?.items.filter(isPending) ?? [];
  const unread = feed?.items.filter((n) => n.unread) ?? [];
  const refresh = async (opts: {
    read?: string[];
    notifications?: boolean;
  }) => {
    await client.inboxPage({ ...opts, limit: 1 });
    bump((v) => v + 1);
  };
  const name = (n: ManagedNotice) =>
    sessions.find((s) => s.sessionId === n.sessionId)?.title ||
    n.title ||
    short(n.sessionId);
  const visit = async (n: ManagedNotice) => {
    await refresh({ read: [n.id] });
    announce(undefined);
    choose(n.sessionId);
    setFocus(n.rootRunId);
    open(n.taskId !== n.sessionId ? "任务树" : "");
    if (n.taskId === n.sessionId)
      window.setTimeout(
        () =>
          document
            .querySelector('[data-turn="' + CSS.escape(n.runId) + '"]')
            ?.scrollIntoView({ block: "center" }),
        500,
      );
  };
  const tabs = [
    "待办",
    "通知",
    "业务待办",
    ...(id ? ["任务树", "投递记录"] : []),
    ...(current && !current.collaborative ? ["自动化"] : []),
  ];
  return (
    <>
      <button
        className="inbox-entry"
        aria-label="任务中心"
        onClick={() => {
          setFocus("");
          open(
            pending.length
              ? "待办"
              : id
                ? "任务树"
                : unread.length
                  ? "通知"
                  : "待办",
          );
        }}
      >
        <Bell size={17} />
        任务中心{pending.length > 0 && <b>{pending.length} 待办</b>}
        {feed?.notifications && unread.length > 0 && (
          <i title={unread.length + " 条未读"} />
        )}
      </button>
      {createPortal(
        <>
          {alert &&
            feed?.notifications &&
            feed.items.some((n) => n.id === alert.id && n.unread) && (
              <button
                className="task-toast"
                role="status"
                onClick={() => void visit(alert).catch((e) => fail(reason(e)))}
              >
                <Bell size={17} />
                {alert.interactionId ? "有新待办" : labels[alert.status]} ·{" "}
                {name(alert)}
                <ArrowUpRight size={16} />
              </button>
            )}
          {opened && (
            <Window
              key={opened + id}
              title="任务中心"
              tabs={tabs}
              initialTab={opened}
              close={() => {
                open("");
                setFocus("");
                bump((n) => n + 1);
              }}
            >
              {(tab, act, version) => {
                if (tab === "任务树" && session)
                  return (
                    <Tree
                      session={session}
                      role={current?.role}
                      teamwork={current?.teamwork}
                      focus={focus}
                      clear={() => setFocus("")}
                      act={act}
                      changed={() => bump((n) => n + 1)}
                    />
                  );
                if (tab === "自动化" && session)
                  return (
                    <Automations
                      session={session}
                      act={act}
                      revision={version}
                    />
                  );
                if (tab === "投递记录" && session)
                  return <Deliveries session={session} act={act} />;
                if (tab === "业务待办")
                  return (
                    <div className="stack">
                      <p>
                        当前空间分配给你的业务任务和审批。在控制台查看和处理。
                      </p>
                      {businessError && <p role="alert">{businessError}</p>}
                      {business?.items.length === 0 && <p>暂无业务待办</p>}
                      {business?.items.map((b) => (
                        <a
                          className="task-link"
                          key={b.id}
                          target="_blank"
                          rel="noreferrer"
                          href={
                            "/work/inbox?" +
                            scope +
                            "&item=" +
                            encodeURIComponent(b.id)
                          }
                        >
                          {b.title} · {b.approvalId ? "审批" : "业务任务"} ↗
                        </a>
                      ))}
                      <Pager
                        history={businessPages}
                        next={business?.nextCursor}
                        move={paginateBusiness}
                      />
                    </div>
                  );
                const todo = tab === "待办";
                const items = todo
                  ? pending
                  : (feed?.items.filter((n) => !isPending(n)) ?? []);
                return (
                  <div className="stack">
                    {error && <p role="alert">{error}</p>}
                    {todo ? (
                      <p>
                        来自所有会话的待处理请求。打开原任务，核对详情后再决定。
                      </p>
                    ) : (
                      <div className="row">
                        <label>
                          <input
                            type="checkbox"
                            checked={!!feed?.notifications}
                            onChange={(e) => {
                              const notifications = e.target.checked;
                              act(() => refresh({ notifications }));
                            }}
                          />{" "}
                          显示站内提醒
                        </label>
                        <button
                          disabled={!unread.length}
                          onClick={() =>
                            act(() =>
                              refresh({ read: unread.map((n) => n.id) }),
                            )
                          }
                        >
                          全部标为已读
                        </button>
                      </div>
                    )}
                    {!items.length && (
                      <p className="task-empty">
                        {!feed
                          ? "正在同步…"
                          : todo
                            ? "当前没有待处理请求"
                            : "暂无任务动态"}
                      </p>
                    )}
                    {items.map((n) => (
                      <button
                        className="task-link"
                        key={n.id}
                        onClick={() => act(() => visit(n))}
                      >
                        <div>
                          <strong>{name(n)}</strong>
                          <small>
                            {n.worker === "router" ? "主任务" : n.worker} ·{" "}
                            {short(n.runId)}
                            {n.channel && " · " + n.channel}
                            {n.issueId && " · " + n.issueId}
                          </small>
                        </div>
                        <small>
                          {n.reason
                            ? n.reason === "REAUTH_REQUIRED"
                              ? "重新授权"
                              : "核对执行结果"
                            : todo
                              ? n.canRespond
                                ? "待处理"
                                : "等待有权限的成员"
                              : labels[n.status]}
                        </small>
                        {n.unread && <i />}
                        <ArrowUpRight size={16} />
                      </button>
                    ))}
                    {todo ? (
                      <Pager
                        history={pendingPages}
                        next={pendingNext}
                        move={paginatePending}
                      />
                    ) : (
                      <Pager
                        history={noticePages}
                        next={feed?.nextCursor}
                        move={paginateNotices}
                      />
                    )}
                  </div>
                );
              }}
            </Window>
          )}
        </>,
        document.body,
      )}
    </>
  );
}

function Tree({
  role,
  teamwork,
  session,
  focus,
  clear,
  act,
  changed,
}: {
  role?: string;
  teamwork?: boolean;
  session: ManagedSession;
  focus: string;
  clear: () => void;
  act: Action;
  changed: () => void;
}) {
  const [decisions, setDecisions] = useState<TeamDecision[]>([]);
  const [data, show] = useState<TaskTree>(),
    [error, fail] = useState("");
  useEffect(() => {
    let disposed = false,
      timer: number;
    const poll = async () => {
      try {
        const t = await session.taskTree(focus || undefined);
        if (teamwork && (role === "owner" || role === "approver")) {
          const entries = await session.teamAudit();
          if (!disposed) setDecisions(entries);
        }
        if (!disposed) {
          show(t);
          fail("");
        }
      } catch (e) {
        if (!disposed) {
          fail(reason(e));
          show(undefined);
        }
      }
      if (!disposed) timer = window.setTimeout(poll, 2200);
    };
    void poll();
    return () => {
      disposed = true;
      window.clearTimeout(timer);
    };
  }, [session, focus, teamwork, role]);
  if (error) return <p role="alert">{error}</p>;
  if (!data) return <p>正在获取进度…</p>;
  const roots = data.tasks.filter((t) => !t.parentId).reverse();
  const node = (t: ManagedTask): React.ReactNode => {
    const sub = data.tasks.filter(
      (child) =>
        child.parentId === t.sessionId && child.parentRunId === t.runId,
    );
    return (
      <section
        key={t.runId}
        className={t.parentId ? "task-child" : "task-root"}
      >
        <div className="task-line">
          <GitFork size={14} />
          <b>{t.parentId ? t.worker : "主任务"}</b>{" "}
          <small>
            {short(t.runId)}
            {t.detached ? " · 后台" : ""}
          </small>
          <em className={t.pending.length ? "waiting" : t.status}>
            {t.pending.length ? "待处理" : labels[t.status]}
          </em>
        </div>
        {t.output != null && (
          <details>
            <summary>查看结果</summary>
            <pre>{summary(t.output)}</pre>
          </details>
        )}
        {t.error && (
          <details>
            <summary>失败原因</summary>
            <pre>{t.error}</pre>
          </details>
        )}
        {t.reportRunId && <small>已汇报至 {short(t.reportRunId)}</small>}
        {t.parentId &&
          t.pending.map((i) => (
            <div className="stack task-review" key={i.id}>
              <b>{i.call?.name || i.kind}</b>
              {i.canRespond === false ? <small>等待有权限的成员审批</small> : (
                <pre>
                  {String(
                    i.call?.arguments?.proposal ??
                      JSON.stringify(i.call?.arguments, null, 2),
                  )}
                </pre>
              )}
              {i.canRespond !== false && i.kind === "confirmation" &&
                (!role || role === "owner" || role === "approver") && (
                  <div className="row">
                    <button
                      className="primary"
                      onClick={() =>
                        act(async () => {
                          await session.respondTask(t, i.id, true);
                          changed();
                        }, "已同意")
                      }
                    >
                      同意子任务
                    </button>
                    <button
                      className="danger"
                      onClick={() =>
                        act(async () => {
                          await session.respondTask(t, i.id, false);
                          changed();
                        }, "已拒绝")
                      }
                    >
                      拒绝子任务
                    </button>
                  </div>
                )}
            </div>
          ))}
        {t.parentId &&
          (!role || role === "owner" || role === "contributor") &&
          !finished(t.status) && (
            <div className="row">
              <button
                onClick={() => {
                  const text = prompt("给 " + t.worker + " 补充指令")?.trim();
                  if (text) act(() => session.steerTask(t, text), "已提交");
                }}
              >
                补充指令
              </button>
              {(!role || role === "owner") && (
                <button
                  className="danger"
                  onClick={() => {
                    if (confirm("取消 " + t.worker + " 的任务？"))
                      act(() => session.cancelTask(t), "已请求取消");
                  }}
                >
                  取消子任务
                </button>
              )}
            </div>
          )}
        {teamwork &&
          role === "owner" &&
          t.parentId &&
          roots.some(
            (root) => root.runId === t.rootRunId && root.status === "SUCCEEDED",
          ) &&
          t.status === "FAILED" &&
          !decisions.some((d) => d.sessionId === t.sessionId) && (
            <button
              onClick={() =>
                act(() => session.retryTask(t), "已提交只读分支重试")
              }
            >
              仅重试此只读分支
            </button>
          )}
        {sub.map(node)}
      </section>
    );
  };
  return (
    <>
      {focus && <button onClick={clear}>查看本会话全部任务</button>}
      <p>
        子任务 · 进行中 {data.active} · 完成 {data.succeeded} · 失败 {data.failed}
         · 取消 {data.cancelled}
      </p>
      {decisions
        .filter((d) => !focus || d.rootRunId === focus)
        .map((d) => (
          <details className="task-root" key={d.interactionId}>
            <summary>
              工单 · {d.arguments.title} ·{" "}
              {(
                {
                  UNKNOWN: "等待查证",
                  NOT_FOUND: "未查到结果",
                  REAUTH_REQUIRED: "需要重新授权",
                  QUEUED: "等待执行",
                  APPROVED: "已同意",
                  DENIED: "已拒绝",
                  CANCELLED: "已取消",
                  CONFIRMED: "已核实",
                } as Record<string, string>
              )[d.state] ?? d.state}
            </summary>
            <p>
              发起人 {d.initiator} · 审批人 {d.approver} · 第 {d.revision}{" "}
              次审批
            </p>
            <p>{d.arguments.description}</p>
            {d.budget && (
              <small>
                模型请求 {d.budget.used}/{d.budget.maxModelCalls} · 截止{" "}
                {new Date(d.budget.deadline).toLocaleString()}
              </small>
            )}
            {["UNKNOWN", "NOT_FOUND"].includes(d.state) && (
              <button
                onClick={() => act(() => session.reconcileTask(d), "已查证")}
              >
                查询原工单
              </button>
            )}
            {["REAUTH_REQUIRED", "NOT_FOUND"].includes(d.state) && (
              <button
                onClick={() => {
                  if (confirm("重新授权创建此工单？"))
                    act(() => session.reauthorizeTask(d), "已重新授权");
                }}
              >
                重新授权
              </button>
            )}
            <pre>
              {d.issueId && "工单 " + d.issueId}
              {"\n"}
              {d.executionId && "执行 " + d.executionId}
            </pre>
          </details>
        ))}
      {roots.length ? (
        roots.map(node)
      ) : (
        <p className="task-empty">还没有任务</p>
      )}
    </>
  );
}
function summary(value: unknown) {
  const content = (value as { content?: { text?: string }[] })?.content;
  return Array.isArray(content)
    ? content.map((c) => c.text).join("\n")
    : JSON.stringify(value, null, 2);
}

function Automations({
  session,
  act,
  revision,
}: {
  session: ManagedSession;
  act: Action;
  revision: number;
}) {
  const [items, list] = useState<ManagedTrigger[]>([]),
    [kind, select] = useState("once"),
    [error, fail] = useState("");
  useEffect(() => {
    let live = true;
    const load = () =>
      session.triggers().then(
        (r) => {
          if (live) {
            list(r);
            fail("");
          }
        },
        (e) => {
          if (live) fail(reason(e));
        },
      );
    void load();
    const timer = setInterval(load, 4000);
    return () => {
      live = false;
      clearInterval(timer);
    };
  }, [session, revision]);
  return (
    <>
      <p>触发后向当前会话提交请求。已有任务运行时，新的请求按顺序排队。</p>
      <form
        onSubmit={(e) => {
          e.preventDefault();
          const data = new FormData(e.currentTarget);
          const input = String(data.get("input")).trim();
          const everyMs = Number(data.get("seconds")) * 1000;
          act(
            () =>
              session.createTrigger(
                kind === "event"
                  ? { kind, input }
                  : kind === "interval"
                    ? { kind, input, at: Date.now() + everyMs, everyMs }
                    : {
                        kind: "once",
                        input,
                        at: new Date(String(data.get("at"))).getTime(),
                      },
              ),
            "已创建自动化",
          );
        }}
      >
        <select
          aria-label="触发方式"
          value={kind}
          onChange={(e) => select(e.target.value)}
        >
          <option value="once">指定时间</option>
          <option value="interval">固定间隔</option>
          <option value="event">外部事件</option>
        </select>
        {kind === "once" && (
          <input
            required
            name="at"
            aria-label="触发时间"
            type="datetime-local"
          />
        )}
        {kind === "interval" && (
          <label>
            间隔（秒）
            <input
              name="seconds"
              type="number"
              min="1"
              defaultValue={3600}
              required
            />
          </label>
        )}
        <textarea
          name="input"
          aria-label="自动化指令"
          placeholder="每次触发时要做什么？"
          required
        />
        <button className="primary">
          <Clock3 size={16} />
          创建自动化
        </button>
      </form>
      {error && <p role="alert">{error}</p>}
      {items.map((t) => (
        <section className="task-root" key={t.id}>
          <div className="task-line">
            <b>{t.input}</b>
            <em>
              {
                {
                  active: "启用中",
                  disabled: "已停用",
                  completed: "已完成",
                  blocked: "无权限",
                }[t.state]
              }
            </em>
          </div>
          <small>
            {t.kind === "event"
              ? "外部事件"
              : t.kind === "interval"
                ? "每 " + t.everyMs / 1000 + " 秒"
                : "单次"}
            {t.state === "active" &&
              t.nextAt > 0 &&
              " · 下次 " + new Date(t.nextAt).toLocaleString()}
          </small>
          {t.lastRunId && (
            <p>
              最近任务 {short(t.lastRunId)} ·{" "}
              {new Date(t.lastAt!).toLocaleString()}
            </p>
          )}
          {t.kind === "event" && (
            <details>
              <summary>事件 ID 与触发</summary>
              <code>{t.id}</code>
              {t.state === "active" && (
                <button
                  onClick={() => {
                    const id = prompt(
                      "输入来源事件 ID，重复 ID 将复用原任务",
                    )?.trim();
                    if (id)
                      act(() => session.fireTrigger(t.id, id), "已提交事件");
                  }}
                >
                  发送事件
                </button>
              )}
            </details>
          )}
          {t.state === "active" && (
            <button
              className="danger"
              onClick={() => act(() => session.disableTrigger(t.id), "已停用")}
            >
              停用
            </button>
          )}
        </section>
      ))}
    </>
  );
}
