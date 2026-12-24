import { useState, useEffect, type FormEvent } from "react";
import {
  type ManagedSession,
  type SessionMembers,
  type SharedRole,
} from "@agentrt/agent-sdk";

export const roleNames = {
  owner: "所有者",
  viewer: "查看者",
  contributor: "协作者",
  approver: "审批者",
};

export function Members({
  session,
  role,
}: {
  session: ManagedSession;
  role: SessionMembers["role"];
}) {
  const [list, setList] = useState<SessionMembers>();
  const [error, fail] = useState(""),
    [busy, pending] = useState(false);
  const [open, toggle] = useState(false);
  useEffect(() => {
    if (!open) return;
    let active = true;
    session
      .members()
      .then((v) => {
        if (active) setList(v);
      })
      .catch((e) => {
        if (active) fail(e.message);
      });
    return () => {
      active = false;
    };
  }, [session, open, role]);
  const run = async (action: () => Promise<unknown>) => {
    pending(true);
    fail("");
    try {
      await action();
      setList(await session.members());
    } catch (e) {
      fail(e instanceof Error ? e.message : String(e));
    } finally {
      pending(false);
    }
  };
  const invite = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const form = event.currentTarget,
      data = new FormData(form);
    void run(async () => {
      await session.invite(
        String(data.get("username")).trim(),
        String(data.get("role")) as SharedRole,
        Date.now() + Number(data.get("days")) * 86400000,
      );
      form.reset();
    });
  };
  return (
    <details
      className="participation"
      onToggle={(e) => toggle(e.currentTarget.open)}
    >
      <summary>
        共享会话 · {roleNames[role]}
        <span>成员与渠道</span>
      </summary>
      {role === "owner" && (
        <>
          <p>
            新成员可以阅读全部会话记录。协作者能提问和补充指令，审批者能同意或拒绝请求。
          </p>
          <form onSubmit={invite}>
            <input
              name="username"
              aria-label="成员账号"
              required
              placeholder="输入平台账号"
            />
            <select name="role" aria-label="成员角色">
              <option value="viewer">查看者</option>
              <option value="contributor">协作者</option>
              <option value="approver">审批者</option>
            </select>
            <select name="days" aria-label="共享时长" defaultValue="7">
              {[1, 7, 30, 90].map((n) => (
                <option value={n} key={n}>
                  {n} 天
                </option>
              ))}
            </select>
            <button className="primary" disabled={busy}>
              邀请成员
            </button>
          </form>
          {list?.members.map((m) => (
            <div className="row" key={m.user}>
              <b>{m.username}</b>
              <span>{roleNames[m.role]}</span>
              <small>
                {m.expiresAt <= Date.now()
                  ? "已到期"
                  : new Date(m.expiresAt).toLocaleDateString() + " 到期"}
              </small>
              <button
                disabled={busy}
                onClick={() => void run(() => session.revoke(m.user))}
              >
                撤销访问
              </button>
            </div>
          ))}
        </>
      )}
      <p>
        使用 CLI 的 channel connect
        绑定外部会话。撤销成员访问时，其渠道凭据同时失效。
      </p>
      {list?.channels.map((c) => (
        <div className="row" key={c.id}>
          <b>{c.source.channel}</b>
          <span>{c.source.subject}</span>
          <small>
            {c.expiresAt <= Date.now()
              ? "已到期"
              : new Date(c.expiresAt).toLocaleDateString() + " 到期"}
          </small>
          <button
            disabled={busy}
            onClick={() => void run(() => session.disconnectChannel(c.id))}
          >
            断开渠道
          </button>
        </div>
      ))}
      {error && <p role="alert">{error}</p>}
    </details>
  );
}
