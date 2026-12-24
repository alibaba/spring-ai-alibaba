import {
  useEffect,
  useRef,
  useState,
  type ReactNode,
  type FormEvent,
} from "react";
import { X, Check, RotateCw, Plus, GitBranch } from "lucide-react";
import {
  Fault,
  type ManagedAgentClient,
  type ManagedDefinition,
  type ManagedMemoryStore,
  type ManagedSession,
  type ManagedWorkspace,
  type ManagedCheckpoint,
  type Data,
} from "@agentrt/agent-sdk";

export type Action = (task: () => Promise<unknown>, note?: string) => void;
export function Window({
  initialTab,
  title,
  tabs,
  close,
  children,
}: {
  title: string;
  initialTab?: string;
  tabs: string[];
  close: () => void;
  children: (tab: string, act: Action, refresh: number) => ReactNode;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  const [tab, select] = useState(initialTab ?? tabs[0]),
    [busy, setBusy] = useState(false),
    [note, notify] = useState(""),
    [error, fail] = useState(""),
    [rev, bump] = useState(0);
  useEffect(() => {
    const dialog = ref.current!;
    dialog.showModal();
    return () => dialog.close();
  }, []);
  const act: Action = async (task, note) => {
    if (busy) return;
    setBusy(true);
    fail("");
    notify("");
    try {
      await task();
      if (note) {
        notify(note);
        bump((n) => n + 1);
      }
    } catch (err) {
      fail(
        err instanceof Fault && err.status === 409
          ? "操作冲突，请刷新后核对。" + err.message
          : err instanceof Error
            ? err.message
            : String(err),
      );
    } finally {
      setBusy(false);
    }
  };
  return (
    <dialog ref={ref} className="settings" aria-label={title} onCancel={close}>
      <div className="row">
        <h2>{title}</h2>
        <button
          aria-label="刷新设置"
          disabled={busy}
          onClick={() => {
            bump((n) => n + 1);
            fail("");
            notify("");
          }}
        >
          <RotateCw size={16} />
        </button>
        <button aria-label="关闭设置" onClick={close}>
          <X size={18} />
        </button>
      </div>
      <div className="tabs">
        {tabs.map((t) => (
          <button
            disabled={busy}
            key={t}
            aria-pressed={tab === t}
            onClick={() => {
              notify("");
              fail("");
              select(t);
            }}
          >
            {t}
          </button>
        ))}
      </div>
      {error && <p role="alert">{error}</p>}
      {note && (
        <div className="row success" role="status">
          <Check size={16} />
          {note}
        </div>
      )}
      <fieldset disabled={busy} key={tab + rev}>
        {children(tab, act, rev)}
      </fieldset>
    </dialog>
  );
}

// A tab owns its requests. A late response from the previous selection cannot edit the new one.
function Load<T>({
  read,
  children,
}: {
  read: () => Promise<T>;
  children: (data: T) => ReactNode;
}) {
  const [row, put] = useState<{ value: T }>(),
    [error, fail] = useState("");
  useEffect(() => {
    let alive = true;
    read().then(
      (value) => {
        if (alive) put({ value });
      },
      (err) => {
        if (alive) fail(err.message);
      },
    );
    return () => {
      alive = false;
    };
  }, []);
  if (error) return <p role="alert">{error}</p>;
  return row ? <>{children(row.value)}</> : <p>正在读取…</p>;
}
function submit(fn: (data: FormData) => void) {
  return (e: FormEvent<HTMLFormElement>) => {
    e.preventDefault();
    fn(new FormData(e.currentTarget));
  };
}
function str(data: FormData, key: string) {
  return String(data.get(key) ?? "");
}
function Select({
  label,
  value,
  change,
  rows,
  empty,
}: {
  label: string;
  value: string;
  change: (id: string) => void;
  rows: { name: string; id: string }[];
  empty?: string;
}) {
  return (
    <label>
      {label}
      <select
        aria-label={label}
        value={value}
        onChange={(e) => change(e.target.value)}
      >
        {empty && <option value="">{empty}</option>}
        {rows.map((r) => (
          <option key={r.id} value={r.id}>
            {r.name}
          </option>
        ))}
      </select>
    </label>
  );
}
function MemoryEditor({
  store,
  act,
}: {
  store: ManagedMemoryStore;
  act: Action;
}) {
  const [path, choose] = useState("");
  const personal = store.id.startsWith("ms_personal_");
  return (
    <Load read={() => store.list()}>
      {(items) => (
        <>
          <Select
            label="记忆文档"
            value={path}
            empty="新增文档"
            rows={items.map((m) => ({
              name: m.path + " · v" + m.headVersion,
              id: m.path,
            }))}
            change={choose}
          />
          {personal && (
            <p>
              新会话会自动读取 profile.md 中的偏好，其他文档由 Agent
              按需查阅。修改或删除不会更改已有对话。
            </p>
          )}
          <Load
            key={path}
            read={() =>
              path
                ? store.get(path)
                : Promise.resolve({ path: "", content: "", headVersion: 0 })
            }
          >
            {(doc) => (
              <>
                <form
                  onSubmit={submit((f) =>
                    act(
                      () =>
                        store.put(
                          str(f, "path").trim(),
                          str(f, "text"),
                          doc.headVersion,
                        ),
                      "记忆已保存",
                    ),
                  )}
                >
                  <label>
                    记忆路径
                    <input
                      required
                      name="path"
                      readOnly={!!path}
                      defaultValue={
                        path ||
                        (personal && !items.some((i) => i.path === "profile.md")
                          ? "profile.md"
                          : "")
                      }
                      placeholder="notes/preferences.md"
                    />
                  </label>
                  <label>
                    记忆内容
                    <textarea
                      required
                      name="text"
                      rows={5}
                      defaultValue={doc.content}
                    />
                  </label>
                  <div className="row">
                    <button className="primary">保存记忆</button>
                    {path && (
                      <button
                        type="button"
                        className="danger"
                        onClick={() => {
                          if (confirm("永久删除这份记忆和历史版本？"))
                            act(
                              () => store.delete(path, doc.headVersion),
                              "已删除记忆",
                            );
                        }}
                      >
                        忘记
                      </button>
                    )}
                  </div>
                </form>
                {path && (
                  <details>
                    <summary>版本记录</summary>
                    <Load read={() => store.versions(path)}>
                      {(versions) =>
                        versions.map((v) => (
                          <p key={v.version}>
                            v{v.version} · {v.content}
                          </p>
                        ))
                      }
                    </Load>
                  </details>
                )}
              </>
            )}
          </Load>
        </>
      )}
    </Load>
  );
}
function SubagentEditor({ w, act }: { w: ManagedWorkspace; act: Action }) {
  const [name, select] = useState("");
  return (
    <Load read={() => w.subagents()}>
      {(names) => (
        <>
          <Select
            label="子 Agent"
            rows={names.map((id) => ({ id, name: id }))}
            empty="新建子 Agent"
            value={name}
            change={select}
          />
          <Load
            key={name}
            read={async () =>
              name
                ? (await w.subagent(name)).content
                : "---\ndescription: 检查任务结果并请求确认\ntools: [request_review]\n---\n核对任务结果，必要时调用 request_review 请用户确认。"
            }
          >
            {(definition) => (
              <form
                onSubmit={(e) => {
                  e.preventDefault();
                  const data = new FormData(e.currentTarget);
                  act(
                    () =>
                      w.putSubagent(
                        String(data.get("name")),
                        String(data.get("definition")),
                      ),
                    "子 Agent 已保存，请发布并应用",
                  );
                }}
              >
                <input
                  name="name"
                  aria-label="子 Agent 名称"
                  readOnly={!!name}
                  defaultValue={name}
                  required
                  placeholder="例如 review"
                />
                <textarea
                  aria-label="子 Agent 定义"
                  name="definition"
                  defaultValue={definition}
                  rows={8}
                  required
                />
                <p>
                  工具权限按 tools
                  列表限制，空列表表示不授予业务工具。省略此字段会继承主 Agent
                  的工具配置。
                </p>
                <div className="row">
                  <button className="primary">保存子 Agent</button>
                  {name && (
                    <button
                      type="button"
                      className="danger"
                      onClick={() => {
                        if (confirm("从草稿删除 " + name + "？"))
                          act(() => w.removeSubagent(name), "已删除");
                      }}
                    >
                      删除子 Agent
                    </button>
                  )}
                </div>
              </form>
            )}
          </Load>
        </>
      )}
    </Load>
  );
}
function DraftEditor({
  w,
  skill,
  act,
}: {
  w: ManagedWorkspace;
  skill: boolean;
  act: Action;
}) {
  const [path, choose] = useState("");
  return (
    <Load
      read={async () =>
        skill
          ? (await w.skills()).map((s) => s.dirName)
          : (await w.files()).files
      }
    >
      {(paths) => (
        <>
          <Select
            label={skill ? "Skill" : "工作区文件"}
            rows={paths.map((id) => ({ id, name: id }))}
            empty={skill ? "新增 Skill" : "新增文件"}
            value={path}
            change={choose}
          />
          <Load
            key={path}
            read={async () => {
              const s = path && skill ? await w.skill(path) : undefined;
              return {
                text: path
                  ? skill
                    ? s?.markdown
                    : (await w.read(path)).content
                  : "",
                resources: s?.resources,
              };
            }}
          >
            {(doc) => (
              <form
                onSubmit={submit((f) =>
                  act(async () => {
                    const key = str(f, "key").trim();
                    if (!path && paths.includes(key))
                      throw Error("已有同名内容，请选择后再编辑");
                    if (skill)
                      await w.putSkill(key, str(f, "text"), doc.resources);
                    else await w.write(key, str(f, "text"));
                  }, "已保存到工作区草稿，请发布并应用到 Agent"),
                )}
              >
                <label>
                  {skill ? "Skill 目录" : "文件路径"}
                  <input
                    required
                    name="key"
                    defaultValue={path}
                    readOnly={!!path}
                    placeholder={skill ? "weekly-review" : "AGENTS.md"}
                  />
                </label>
                <label>
                  {skill ? "SKILL.md" : "文件内容"}
                  <textarea
                    rows={6}
                    required
                    name="text"
                    defaultValue={doc.text}
                    placeholder={
                      skill
                        ? "---\nname: weekly-review\ndescription: 总结周报\n---\n整理一周的进展。"
                        : "填写工作区指令或文件内容"
                    }
                  />
                </label>
                <div className="row">
                  <button className="primary">保存草稿</button>
                  {path && (
                    <button
                      type="button"
                      className="danger"
                      onClick={() => {
                        if (confirm("从工作区草稿移除 " + path + "？"))
                          act(async () => {
                            if (skill) await w.removeSkill(path);
                            else await w.remove(path);
                          }, "已从草稿移除");
                      }}
                    >
                      移除
                    </button>
                  )}
                </div>
              </form>
            )}
          </Load>
        </>
      )}
    </Load>
  );
}
function McpEditor({ w, act }: { w: ManagedWorkspace; act: Action }) {
  const [name, choose] = useState("");
  return (
    <Load read={() => w.tools()}>
      {({ tools, mcpServers }) => {
        const server = mcpServers.find((m) => m.name === name);
        const policy = tools.find(
          (t) => t.type === "mcp_toolset" && t.mcpServerName === name,
        )?.defaultConfig;
        return (
          <>
            <Select
              label="MCP 服务"
              rows={mcpServers.map((m) => ({ id: m.name, name: m.name }))}
              empty="添加服务"
              value={name}
              change={choose}
            />
            <form
              key={name}
              onSubmit={submit((f) =>
                act(async () => {
                  const id = str(f, "name").trim();
                  if (!name && mcpServers.some((m) => m.name === id))
                    throw Error("已有同名服务，请选择后再编辑");
                  await w.setMcp(
                    {
                      name: id,
                      url: str(f, "url").trim(),
                      transport: server?.transport || "http",
                    },
                    str(f, "policy") as "always_ask" | "always_allow" | "deny",
                  );
                }, "MCP 配置已保存，请发布并应用到 Agent"),
              )}
            >
              <label>
                服务名称
                <input
                  name="name"
                  required
                  defaultValue={name}
                  readOnly={!!name}
                />
              </label>
              <label>
                服务地址
                <input
                  name="url"
                  required
                  type="url"
                  defaultValue={server?.url}
                  placeholder="https://example.org/mcp"
                />
              </label>
              <label>
                工具权限
                <select
                  name="policy"
                  defaultValue={
                    policy?.enabled === false
                      ? "deny"
                      : (policy?.permissionPolicy?.type ?? "always_ask")
                  }
                >
                  <option value="always_ask">每次询问</option>
                  <option value="always_allow">允许调用</option>
                  <option value="deny">禁用</option>
                </select>
              </label>
              <div className="row">
                <button className="primary">保存草稿</button>
                {name && (
                  <button
                    className="danger"
                    type="button"
                    onClick={() => {
                      if (confirm("从草稿移除服务及关联工具？"))
                        act(() => w.removeMcp(name), "已从草稿移除");
                    }}
                  >
                    移除服务
                  </button>
                )}
              </div>
            </form>
          </>
        );
      }}
    </Load>
  );
}

function SandboxTools({ w, act }: { w: ManagedWorkspace; act: Action }) {
  return (
    <Load read={() => w.tools()}>
      {({ tools, mcpServers }) => {
        const entry = tools.find((t) => t.type === "agent_toolset");
        const keys = ["execute", "read_file", "write_file"];
        const configs: Data[] = entry?.configs ?? [];
        return (
          <form
            onSubmit={submit((f) =>
              act(async () => {
                const next = keys.map((name) => {
                  const policy = str(f, name);
                  return {
                    ...configs.find((x) => x.name === name),
                    name,
                    enabled: policy !== "deny",
                    permissionPolicy: { type: policy },
                  };
                });
                await w.setTools({
                  mcpServers,
                  tools: [
                    ...tools.filter((t) => t !== entry),
                    {
                      ...entry,
                      type: "agent_toolset",
                      defaultConfig: entry?.defaultConfig ?? { enabled: false },
                      configs: [
                        ...configs.filter((x) => !keys.includes(x.name)),
                        ...next,
                      ],
                    },
                  ],
                });
              }, "沙箱权限已保存到草稿"),
            )}
          >
            <small>权限只作用于托管环境中的工具。</small>
            {keys.map((name, i) => {
              const config = configs.find((x) => x.name === name);
              const enabled =
                config?.enabled ?? entry?.defaultConfig?.enabled ?? true;
              const policy = enabled
                ? (config?.permissionPolicy?.type ??
                  entry?.defaultConfig?.permissionPolicy?.type ??
                  "always_allow")
                : "deny";
              return (
                <label key={name}>
                  {["执行命令", "读取文件", "写入文件"][i]}
                  <select name={name} defaultValue={policy}>
                    <option value="deny">禁用</option>
                    <option value="always_ask">每次询问</option>
                    <option value="always_allow">允许调用</option>
                  </select>
                </label>
              );
            })}
            <button>保存沙箱权限</button>
          </form>
        );
      }}
    </Load>
  );
}
export function AgentSettings({
  client: c,
  id,
  close,
  refresh,
}: {
  client: ManagedAgentClient;
  id: string;
  close: () => void;
  refresh: () => Promise<void>;
}) {
  const [workspace, select] = useState(""),
    [memory, choose] = useState("");
  return (
    <Window
      title="Agent 设置"
      tabs={["身份", "记忆", "工作区", "子 Agent", "Skill", "MCP"]}
      close={close}
    >
      {(tab, act) => (
        <Load read={() => c.definition(id)}>
          {(d) => {
            const stores = d.defaultMemoryStoreIds ?? [];
            const save = (patch: Partial<ManagedDefinition>) =>
              act(async () => {
                await c.updateDefinition(id, { ...d, ...patch });
                await refresh();
              }, "Agent 已更新，新会话将使用新版本");
            if (tab === "身份")
              return (
                <>
                  <p>
                    {d.name} · v{d.version} · 旧会话继续使用创建时的版本。
                  </p>
                  <form
                    onSubmit={submit((f) => {
                      const system = str(f, "instructions");
                      save({
                        name: str(f, "name").trim(),
                        model: str(f, "model"),
                        system,
                        workspaceBinding: d.workspaceBinding && {
                          ...d.workspaceBinding,
                          instructions: system,
                        },
                        defaultEnvironmentId:
                          str(f, "env") || d.defaultEnvironmentId,
                      });
                    })}
                  >
                    <label>
                      Agent 名称
                      <input required name="name" defaultValue={d.name} />
                    </label>
                    <label>
                      模型
                      <input required name="model" defaultValue={d.model} />
                    </label>
                    <Load read={() => c.environments()}>
                      {(env) => (
                        <label>
                          默认执行环境
                          <select
                            name="env"
                            defaultValue={d.defaultEnvironmentId}
                          >
                            <option value="">沿用当前环境</option>
                            {env.map((e) => (
                              <option key={e.id} value={e.id}>
                                {e.name}
                              </option>
                            ))}
                          </select>
                        </label>
                      )}
                    </Load>
                    <label>
                      专属指令
                      <textarea
                        name="instructions"
                        rows={4}
                        defaultValue={
                          d.workspaceBinding
                            ? (d.workspaceBinding.instructions ?? "")
                            : d.system
                        }
                      />
                    </label>
                    <button className="primary">保存身份</button>
                  </form>
                  <details>
                    <summary>已发布版本与可用工具</summary>
                    <Load
                      read={() =>
                        Promise.all([c.agentVersions(id), c.activeTools(id)])
                      }
                    >
                      {([history, active]) => (
                        <>
                          <p>
                            {history.versions
                              .map((v) => "v" + v.version)
                              .join(" · ")}
                          </p>
                          {active.tools?.map((t) => (
                            <p key={t.name}>
                              {t.name} · {t.source}
                            </p>
                          ))}
                        </>
                      )}
                    </Load>
                  </details>
                </>
              );
            if (tab === "记忆")
              return (
                <Load read={() => c.stores()}>
                  {(items) => {
                    const selected = memory || stores[0] || items[0]?.id;
                    return (
                      <>
                        <Select
                          label="记忆库"
                          value={selected || ""}
                          rows={items.map((i) => ({
                            ...i,
                            name:
                              i.name +
                              (stores.includes(i.id) ? " · 已绑定" : ""),
                          }))}
                          change={choose}
                        />
                        <div className="row">
                          <button
                            onClick={() => {
                              const name = prompt("记忆库名称")?.trim();
                              if (name)
                                act(
                                  async () =>
                                    choose((await c.createStore(name)).id),
                                  "已创建，可绑定到新会话",
                                );
                            }}
                          >
                            <Plus size={15} />
                            新建记忆库
                          </button>
                          {selected &&
                            (stores.includes(selected) ? (
                              <button
                                onClick={() => {
                                  if (
                                    confirm(
                                      "新会话将无法访问此记忆库。确认解绑？",
                                    )
                                  )
                                    save({
                                      defaultMemoryStoreIds: stores.filter(
                                        (i) => i !== selected,
                                      ),
                                    });
                                }}
                              >
                                解除绑定
                              </button>
                            ) : (
                              <button
                                onClick={() =>
                                  save({
                                    defaultMemoryStoreIds: [
                                      ...stores,
                                      selected,
                                    ],
                                  })
                                }
                              >
                                绑定到 Agent
                              </button>
                            ))}
                        </div>
                        {selected && (
                          <MemoryEditor
                            key={selected}
                            store={c.memory(selected)}
                            act={act}
                          />
                        )}
                      </>
                    );
                  }}
                </Load>
              );
            return (
              <Load read={() => c.workspaces()}>
                {(items) => {
                  const selected = workspace || d.workspaceId || items[0]?.id,
                    w = selected && c.workspace(selected);
                  const apply = async (version?: number) => {
                    if (w) {
                      await c.adoptWorkspace(
                        id,
                        w.id,
                        version ?? (await w.publish()).version,
                        d.version,
                      );
                      await refresh();
                    }
                  };
                  return (
                    <>
                      <Select
                        label="Workspace"
                        rows={items.map((i) => ({
                          ...i,
                          name:
                            i.name +
                            (i.id === d.workspaceId
                              ? " · 已绑定 v" + d.workspaceBinding?.version
                              : ""),
                        }))}
                        value={selected || ""}
                        change={select}
                      />
                      <div className="row">
                        {tab === "工作区" && (
                          <button
                            onClick={() => {
                              const name = prompt("工作区名称")?.trim();
                              if (name)
                                act(
                                  async () =>
                                    select((await c.createWorkspace(name)).id),
                                  "工作区已创建",
                                );
                            }}
                          >
                            <Plus size={15} />
                            新建工作区
                          </button>
                        )}
                        {w && (
                          <button
                            className="primary"
                            onClick={() =>
                              act(
                                () => apply(),
                                "工作区已应用，新会话将使用新版本",
                              )
                            }
                          >
                            发布并应用
                          </button>
                        )}
                      </div>
                      <p>
                        保存只更新草稿。发布并应用会把整个工作区绑定到 {d.name}{" "}
                        的新版本。
                      </p>
                      {!!d.workspaceBinding?.overrides?.length && (
                        <p>
                          保留 Agent 自定义项 ·{" "}
                          {d.workspaceBinding.overrides.join("、")}
                        </p>
                      )}
                      {w && (
                        <div key={w.id} className="stack">
                          {tab === "子 Agent" ? (
                            <SubagentEditor w={w} act={act} />
                          ) : tab === "MCP" ? (
                            <McpEditor w={w} act={act} />
                          ) : (
                            <DraftEditor
                              w={w}
                              skill={tab === "Skill"}
                              act={act}
                            />
                          )}
                          {tab === "工作区" && (
                            <details>
                              <summary>沙箱工具权限</summary>
                              <SandboxTools w={w} act={act} />
                            </details>
                          )}
                          {tab === "工作区" && (
                            <details>
                              <summary>已发布版本</summary>
                              <Load read={() => w.revisions()}>
                                {(rows) =>
                                  rows.map((r) => (
                                    <div className="row" key={r.version}>
                                      v{r.version} ·{" "}
                                      {new Date(r.createdAt).toLocaleString()}
                                      <button
                                        onClick={() =>
                                          act(
                                            () => apply(r.version),
                                            "已切换工作区版本",
                                          )
                                        }
                                      >
                                        应用此版本
                                      </button>
                                    </div>
                                  ))
                                }
                              </Load>
                            </details>
                          )}
                        </div>
                      )}
                    </>
                  );
                }}
              </Load>
            );
          }}
        </Load>
      )}
    </Window>
  );
}

function Records({
  session: s,
  act,
}: {
  session: ManagedSession;
  act: Action;
}) {
  const [id, inspect] = useState(""),
    [kind, choose] = useState("消息"),
    [cursors, page] = useState<string[]>([]);
  const read = async () => {
    const at = cursors.at(-1);
    if (kind === "事件") {
      const r = await s.listEvents(at, 25);
      return {
        items: r.events,
        cursor: r.events.length === 25 ? r.cursor : null,
      };
    }
    return kind === "消息" ? s.listMessages(at, 25) : s.listRuns(at, 25);
  };
  return (
    <>
      <form
        className="row"
        onSubmit={submit((f) => inspect(str(f, "request")))}
      >
        <input
          placeholder="请求 ID"
          aria-label="请求 ID"
          name="request"
          required
        />
        <button>查询回执</button>
      </form>
      {id && (
        <Load key={id} read={() => s.receipt(id)}>
          {(data) => <pre>{JSON.stringify(data, null, 2)}</pre>}
        </Load>
      )}
      <div className="row">
        {["消息", "任务", "事件"].map((v) => (
          <button
            key={v}
            aria-pressed={kind === v}
            onClick={() => {
              choose(v);
              page([]);
            }}
          >
            {v}
          </button>
        ))}
      </div>
      <Load key={kind + cursors.length} read={read}>
        {({ items, cursor }) => (
          <>
            {!items.length && <p>暂无记录</p>}
            {items.map((v: Data, i) => (
              <details key={i}>
                <summary>
                  {v.type || v.status || v.text || v.message?.name || "消息"} ·{" "}
                  {v.sequence || v.runId}
                </summary>
                <pre>{JSON.stringify(v, null, 2)}</pre>
                {kind === "任务" && (
                  <>
                    <Load read={() => s.usage(v.runId)}>
                      {(u) => <small>调用模型 {u.modelCalls} 次</small>}
                    </Load>
                    {["RUNNING", "WAITING", "SUSPENDED"].includes(v.status) && (
                      <div className="row">
                        <button
                          onClick={() => {
                            const input = prompt("补充上下文");
                            if (input)
                              act(() => s.inject(v.runId, input), "已注入");
                          }}
                        >
                          补充上下文
                        </button>
                        <button
                          onClick={() => {
                            const key = prompt("信号名称");
                            if (key) {
                              const value = prompt("信号值");
                              if (value !== null)
                                act(
                                  () => s.signal(v.runId, key, value),
                                  "已发送",
                                );
                            }
                          }}
                        >
                          发送信号
                        </button>
                        <button
                          onClick={() => {
                            const key = prompt("待撤回的信号 ID");
                            if (key)
                              act(() => s.withdraw(v.runId, key), "已撤回");
                          }}
                        >
                          撤回信号
                        </button>
                        <button
                          onClick={() =>
                            act(
                              () => s.resume(v.runId, v.revision),
                              "已请求恢复",
                            )
                          }
                        >
                          恢复任务
                        </button>
                      </div>
                    )}
                  </>
                )}
              </details>
            ))}
            <div className="row">
              <button
                disabled={!cursors.length}
                onClick={() => page(cursors.slice(0, -1))}
              >
                上一页
              </button>
              <button
                disabled={!cursor}
                onClick={() => cursor && page([...cursors, cursor])}
              >
                下一页
              </button>
            </div>
          </>
        )}
      </Load>
    </>
  );
}

async function points(s: ManagedSession) {
  const rows: ManagedCheckpoint[] = [];
  for (;;) {
    const last = Number(rows.at(-1)?.position || 0);
    const result = await s.checkpoints(last);
    if (!result.length) break;
    if (Number(result.at(-1)?.position) <= last)
      throw Error("检查点游标未前进");
    rows.push(...result);
    if (result.length < 100) break;
  }
  return rows.reverse();
}
function SessionFiles({ s, act }: { s: ManagedSession; act: Action }) {
  return (
    <>
      <form
        onSubmit={submit((f) =>
          act(async () => {
            const file = f.get("file") as File;
            const base64 = await new Promise<string>((resolve, reject) => {
              const r = new FileReader();
              r.onload = () => resolve(String(r.result).split(",")[1]);
              r.onerror = () => reject(r.error);
              r.readAsDataURL(file);
            });
            await s.upload(file.name, base64, file.type || undefined);
          }, "文件已上传"),
        )}
      >
        <label>
          上传会话文件
          <input type="file" name="file" required />
        </label>
        <button className="primary">上传</button>
      </form>
      <Load read={() => Promise.all([s.allFiles(), s.allArtifacts()])}>
        {([files, artifacts]) =>
          files.map((f) => {
            const a = artifacts.find((v) => v.fileId === f.id);
            return (
              <div key={f.id} className="row">
                <span>{f.name}</span>
                <small>{f.size} B</small>
                {a ? (
                  <button
                    onClick={() => {
                      if (confirm("撤下该产物？"))
                        act(() => s.deleteArtifact(a.id), "已撤下");
                    }}
                  >
                    撤下产物
                  </button>
                ) : (
                  <button onClick={() => act(() => s.publish(f.id), "已发布")}>
                    发布为产物
                  </button>
                )}
              </div>
            );
          })
        }
      </Load>
    </>
  );
}
export function SessionSettings({
  session: s,
  close,
  open,
}: {
  session: ManagedSession;
  close: () => void;
  open: (id: string) => Promise<void>;
}) {
  return (
    <Window
      title="会话管理"
      tabs={["会话", "记录", "检查点", "文件", "用量"]}
      close={close}
    >
      {(tab, act) => (
        <Load read={() => s.bootstrap()}>
          {({ snapshot: v, capabilities: c }) => {
            if (tab === "记录") return <Records session={s} act={act} />;
            if (tab === "用量")
              return (
                <Load read={() => Promise.all([s.budget(), s.usage()])}>
                  {([b, u]) => (
                    <form
                      onSubmit={submit((f) =>
                        act(
                          () => s.setBudget(Number(f.get("limit")), b.revision),
                          "已更新用量上限",
                        ),
                      )}
                    >
                      <p>此会话已调用模型 {u.modelCalls} 次</p>
                      <label>
                        模型调用上限
                        <input
                          required
                          name="limit"
                          type="number"
                          min={1}
                          defaultValue={b.maxModelCalls}
                        />
                      </label>
                      <button className="primary">保存上限</button>
                    </form>
                  )}
                </Load>
              );
            if (tab === "文件")
              return c.files ? (
                <SessionFiles s={s} act={act} />
              ) : (
                <p>当前环境不支持会话文件。</p>
              );
            if (tab === "检查点")
              return c.checkpoints ? (
                <Load read={() => points(s)}>
                  {(items) => (
                    <>
                      <p>
                        分支从当前选定的上下文开始独立对话。只能选择没有未完成操作的检查点。回退不会撤销已经执行的外部操作。
                      </p>
                      {!items.length && <p>还没有检查点</p>}
                      {items.map((p) => (
                        <div className="row" key={p.position}>
                          <b>位置 {p.position}</b>
                          {c.fork && (
                            <button
                              onClick={() =>
                                act(async () => {
                                  const b = await s.fork(Number(p.position));
                                  await open(b.sessionId);
                                })
                              }
                            >
                              <GitBranch size={15} />
                              创建分支
                            </button>
                          )}
                          {c.restore && p !== items[0] && (
                            <button
                              className="danger"
                              onClick={() => {
                                if (
                                  confirm(
                                    "确认将当前会话恢复到位置 " +
                                      p.position +
                                      "？",
                                  )
                                )
                                  act(async () => {
                                    await s.restore(
                                      Number(p.position),
                                      Number(items[0].position),
                                    );
                                    await open(v.sessionId);
                                  });
                              }}
                            >
                              回退
                            </button>
                          )}
                        </div>
                      ))}
                    </>
                  )}
                </Load>
              ) : (
                <p>当前环境不支持检查点。</p>
              );
            const archived = v.lifecycle === "archived";
            return (
              <>
                <small>
                  会话 ID · {v.sessionId} · Agent v{v.version}
                </small>
                <form
                  onSubmit={submit((f) =>
                    act(async () => {
                      await s.rename(str(f, "title"));
                      await open(v.sessionId);
                    }),
                  )}
                >
                  <label>
                    会话名称
                    <input
                      required
                      name="title"
                      maxLength={160}
                      defaultValue={v.title}
                    />
                  </label>
                  <button className="primary">重命名</button>
                </form>
                <div className="row">
                  <button
                    onClick={() => {
                      if (
                        archived ||
                        confirm("归档将取消未完成的任务，确定归档？")
                      )
                        act(async () => {
                          await s.lifecycle(archived ? "active" : "archived");
                          await open(archived ? v.sessionId : "");
                        });
                    }}
                  >
                    {archived ? "恢复会话" : "归档会话"}
                  </button>
                  {archived && (
                    <button
                      className="danger"
                      onClick={() => {
                        if (confirm("永久删除已归档会话？"))
                          act(async () => {
                            await s.lifecycle("deleted");
                            await open("");
                          });
                      }}
                    >
                      删除会话
                    </button>
                  )}
                </div>
              </>
            );
          }}
        </Load>
      )}
    </Window>
  );
}
