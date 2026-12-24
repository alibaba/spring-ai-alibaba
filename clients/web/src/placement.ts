import type { ManagedSession } from "@agentrt/agent-sdk";

type Session = Pick<ManagedSession, "placement" | "configurePlacement">;
type View = Awaited<ReturnType<Session["placement"]>>;

const reasons: Record<string, string> = {
  closed: "会话已关闭",
  authorization_required: "请先恢复执行授权",
  unfinished_turns: "还有未结束的任务，请等审批、工具执行及排队任务全部结束",
  shared_session: "仅支持私人会话",
};
function node<K extends keyof HTMLElementTagNameMap>(tag: K, text = "") {
  const n = document.createElement(tag);
  n.textContent = text;
  return n;
}

// One view for both the bundled App Server chat and the Cloud Agents console.
// The session object already owns the connection. Never collect or forward a device key.
export function mountPlacement(
  button: HTMLButtonElement,
  session: Session,
  cloud: boolean,
) {
  let revision: number | undefined,
    disposed = false,
    serial = 0;
  const dialog = node("dialog");
  dialog.className = "execution-placement";
  dialog.setAttribute("aria-label", "执行位置");
  const title = node("h2", "执行位置");
  const exit = node("button", "关闭");
  exit.type = "button";
  exit.onclick = () => dialog.close();
  const head = node("div");
  head.append(title, exit);
  const details = node("section");
  const error = node("p");
  error.setAttribute("role", "alert");
  const reload = node("button", "刷新设备");
  reload.type = "button";
  reload.onclick = () => void refresh();
  const location = node(
    "p",
    "会话归属 · " +
      (cloud ? "Cloud Agents" : "本机 App Server") +
      " · " +
      window.location.origin,
  );
  dialog.append(head, location, details, error, reload);
  document.body.append(dialog);
  const failed = (e: unknown) => {
    error.textContent = e instanceof Error ? e.message : "暂时无法读取执行位置";
  };
  async function refresh() {
    const ticket = ++serial;
    details.replaceChildren(node("p", "正在获取执行位置…"));
    error.textContent = "";
    try {
      const view = await session.placement();
      if (disposed || ticket !== serial) return;
      revision = view.revision;
      draw(view);
    } catch (e) {
      if (disposed || ticket !== serial) return;
      details.replaceChildren();
      failed(e);
    }
  }
  function draw(view: View) {
    details.replaceChildren();
    const origin = cloud ? "云端" : "本机";
    const choices = node("div");
    const summary = node("div");
    const message = node(
      "p",
      cloud
        ? "会话记录继续保存在云端。选择设备推理会把允许的消息和工具结果发给设备及其模型服务。设备工具使用对应工作区，仍需原有审批。"
        : "会话保存在当前 App Server。切换到云端服务不会迁移本机会话。",
    );
    if (view.inferenceBlocked)
      details.append(
        node("p", "当前上下文含受限信息或检查点不兼容，无法将推理移到设备。"),
      );
    for (const [id, state] of Object.entries(view.deviceStatus ?? {})) {
      if (state === "offline")
        details.append(node("p", id + " 已离线。绑定保留，等待设备重新连接。"));
      if (state === "changed")
        details.append(
          node(
            "p",
            id + " 的配置已变化。请恢复原配置，或在会话空闲后重新确认。",
          ),
        );
    }
    const blockers = view.blockers.map((key) => reasons[key] ?? key);
    const available = cloud && !blockers.length;
    const controls: HTMLSelectElement[] = [];
    function picker(
      label: string,
      current: string | undefined,
      devices: View["devices"],
    ) {
      const row = node("label");
      const select = node("select");
      select.append(new Option(origin, ""));
      for (const device of devices)
        select.append(
          new Option(
            device.deviceId + " · " + device.workspace,
            device.deviceId,
          ),
        );
      if (current && !devices.some((d) => d.deviceId === current)) {
        const offline = new Option(current + " · 离线", current);
        offline.disabled = true;
        select.append(offline);
      }
      select.value = current ?? "";
      select.disabled = !available || (!devices.length && !current);
      controls.push(select);
      row.append(node("span", label), select);
      choices.append(row);
      return select;
    }
    const harness = picker(
      "Harness · " + view.harness,
      view.harnessDevice,
      view.devices.filter((peer) => view.portable && peer.inference),
    );
    const tools = view.availableTools.map((name) => ({
      name,
      select: picker(
        name,
        view.tools[name],
        view.devices.filter((peer) => peer.tools.includes(name)),
      ),
    }));
    const save = node("button", "确认切换");
    save.type = "button";
    const render = () => {
      const machine = view.devices.find((d) => d.deviceId === harness.value);
      const service = harness.value
        ? (machine?.modelEndpoint ?? "设备离线")
        : origin + "配置";
      const lines = [
        "推理 · " + (harness.value || origin),
        "模型服务 · " + (view.model ?? "默认模型") + " · " + service,
        "工具 · " +
          (tools
            .map(({ name, select }) => name + " → " + (select.value || origin))
            .join("，") || "沿用当前绑定"),
      ];
      const devices = new Set(controls.map((s) => s.value));
      for (const peer of view.devices.filter((d) => devices.has(d.deviceId)))
        lines.push(
          peer.deviceId +
            " · " +
            peer.workspace +
            " · " +
            peer.manifest.slice(0, 12),
        );
      summary.replaceChildren(...lines.map((line) => node("p", line)));
      const changed =
        [...devices].some((id) => view.deviceStatus?.[id] === "changed") ||
        (view.harnessDevice ?? "") !== harness.value ||
        tools.some(
          ({ name, select }) => (view.tools[name] ?? "") !== select.value,
        );
      save.disabled =
        !available ||
        !changed ||
        controls.some((s) => s.selectedOptions[0]?.disabled);
    };
    for (const control of controls) control.onchange = render;
    render();
    details.append(choices, summary, message);
    if (blockers.length)
      details.append(node("p", "暂时无法切换 · " + blockers.join("，")));
    else if (cloud && !view.portable && !tools.length)
      details.append(node("p", "当前会话不支持设备接续。"));
    else if (cloud && !view.devices.length)
      details.append(
        node("p", "没有在线设备。请在已配对设备上启动服务后刷新。"),
      );
    if (!cloud) return;
    details.append(
      node("small", "从下一次请求开始生效 · 配置版本 " + view.revision),
      save,
    );
    save.onclick = async () => {
      const ticket = ++serial;
      save.disabled = reload.disabled = true;
      controls.forEach((s) => (s.disabled = true));
      error.textContent = "";
      try {
        const accepted = await session.configurePlacement(view, {
          harnessDevice: harness.value || null,
          tools: Object.fromEntries(
            tools.map(({ name, select }) => [name, select.value || null]),
          ),
        });
        if (disposed || ticket !== serial) return;
        revision = accepted.revision;
        await refresh();
        if (!disposed) title.textContent = "执行位置已更新";
      } catch (e) {
        if (disposed || ticket !== serial) return;
        failed(e);
        error.textContent += "。请刷新并核对最新配置后再操作。";
      } finally {
        reload.disabled = false;
      }
    };
  }
  const open = () => {
    title.textContent = "执行位置";
    dialog.showModal();
    void refresh();
  };
  button.addEventListener("click", open);
  return {
    get revision() {
      return revision;
    },
    dispose() {
      disposed = true;
      button.removeEventListener("click", open);
      dialog.remove();
    },
  };
}
