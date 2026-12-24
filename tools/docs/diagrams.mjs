// Rebuild the README and Docusaurus figures from the same component layouts.
// Run from the repository root with node tools/docs/diagrams.mjs.
import { writeFileSync } from "node:fs";

const colors = {
  app: ["#e9f1fd", "#acc5e4", "#204571"],
  core: ["#08655f", "#08655f", "#ffffff"],
  state: ["#e1f4ef", "#89c7b8", "#075e55"],
  work: ["#ffffff", "#aebfd3", "#213e58"],
  bus: ["#fff2d8", "#e1bf82", "#794609"],
};
const escape = (s) =>
  s.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;");
for (const lang of ["zh", "en"]) {
  const tr = (s) => s.split("|")[lang === "zh" ? 0 : 1] ?? s;
  let body = [];
  function text(
    x,
    y,
    value,
    size,
    fill,
    weight = 600,
    align = "middle",
    halo = false,
  ) {
    body.push(
      `<text x="${x}" y="${y}" text-anchor="${align}" fill="${fill}" font-size="${size}" font-weight="${weight}"${halo ? ' stroke="#f8fafc" stroke-width="8" stroke-linejoin="round" paint-order="stroke"' : ""}>${escape(tr(value))}</text>`,
    );
  }
  function box(x, y, w, label, kind = "work", h = 74) {
    const [fill, stroke, color] = colors[kind];
    body.push(
      `<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="13" fill="${fill}" stroke="${stroke}" stroke-width="2"/>`,
    );
    text(x + w / 2, y + h / 2 + 8, label, 23, color);
  }
  function boundary(x, y, w, h, title, green = false) {
    const stroke = green ? "#72b4a8" : "#a4bcd7";
    body.push(
      `<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="21" fill="${green ? "#eef9f6" : "#f1f5fb"}" stroke="${stroke}" stroke-width="2" stroke-dasharray="8 6"/>`,
    );
    text(
      x + 22,
      y + 35,
      title,
      21,
      green ? "#08655f" : "#395e87",
      700,
      "start",
    );
  }
  // The path follows the request direction. Return data can share the same connection.
  function link(d, label = "", x = 0, y = 0, style = "") {
    const hint = style.includes("hint");
    const id = hint ? "signal" : "call";
    body.push(
      `<path d="${d}" fill="none" stroke="${hint ? "#967022" : "#476783"}" stroke-width="2.6" stroke-linejoin="round" marker-end="url(#${id})"${style.includes("both") ? ' marker-start="url(#' + id + ')"' : ""}${hint ? ' stroke-dasharray="8 6"' : ""}/>`,
    );
    if (label)
      text(x, y, label, 18, hint ? "#885b0d" : "#375773", 600, "middle", true);
  }
  function save(name, title, h) {
    const source = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 1200 ${h}" width="1200" height="${h}" role="img" aria-labelledby="title">
<title id="title">${escape(tr(title))}</title>
<defs>${["call", "signal"].map((id, i) => `<marker id="${id}" markerWidth="11" markerHeight="11" refX="10" refY="5" orient="auto-start-reverse" markerUnits="userSpaceOnUse"><path d="M0 0L10 5L0 10Z" fill="${i ? "#967022" : "#476783"}"/></marker>`).join("")}</defs>
<rect width="1200" height="${h}" rx="22" fill="#f8fafc"/>
<g font-family="Inter, Arial, PingFang SC, Microsoft YaHei, sans-serif">
${body.join("\n")}
</g>
</svg>
`;
    const file =
      name === "architecture"
        ? `${name}-${lang}.svg`
        : `${name}${lang === "zh" ? "-zh" : ""}.svg`;
    for (const dir of ["docs/assets", "website/static/img/docs-3.0"])
      writeFileSync(`${dir}/${file}`, source);
    body = [];
  }

  // Product map. Each lane is an alternative deployment and owns its state.
  const rows = [
    ["本地开发|Local development", "CLI · Web · ACP", "App Server", "SQLite"],
    [
      "自建服务|Self-hosted service",
      "应用 / 框架集成|App / framework",
      "Session API",
      "PostgreSQL",
    ],
    [
      "云端托管 · Cloud Agents|Cloud Agents",
      "客户端 / SDK|Client / SDK",
      "Agent Service",
      "PostgreSQL",
    ],
  ];
  for (const [i, [title, client, entry, store]] of rows.entries()) {
    const y = 18 + 155 * i;
    boundary(20, y, 1160, 137, title);
    box(46, y + 51, 235, client, "app", 64);
    box(364, y + 51, 217, entry, "work", 64);
    box(670, y + 51, 230, "Durable Runtime", "core", 64);
    box(986, y + 51, 168, store, "state", 64);
    link(`M281 ${y + 83}H361`, i === 2 ? "Gateway" : "HTTP", 322, y + 68);
    link(
      `M581 ${y + 83}H667`,
      ["进程内|Local", "提交|Submit", "委托|Sign"][i],
      625,
      y + 68,
    );
    link(`M900 ${y + 83}H983`, "", 0, 0, "both");
  }
  save(
    "architecture",
    "本地、自建和云端分别保存会话与执行状态|Local, self-hosted and managed deployments each own their state",
    483,
  );

  // Internal components with two directions of claim and commit traffic.
  boundary(319, 24, 563, 415, "Durable Runtime", true);
  box(25, 96, 205, "Agent SDK", "app");
  box(345, 96, 220, "Durable Session", "core");
  box(625, 96, 231, "Durable Execution", "core");
  box(974, 96, 200, "Agent Worker", "app");
  box(345, 243, 220, "事件与消息|Events & history", "state");
  box(625, 243, 231, "租约与检查点|Leases & state", "state");
  box(345, 353, 511, "SQLite  /  PostgreSQL", "work", 60);
  box(958, 243, 232, "Harness + Adapter", "work");
  box(974, 353, 200, "模型与本地工具|Model & tools", "work", 60);
  box(25, 243, 205, "会话视图|Session view", "work");
  link("M230 133H342", "提交|Submit", 287, 117);
  link("M565 133H622");
  link("M974 133H859", "认领 / 提交|Claim / save", 915, 116);
  link("M455 170V240", "记录|Append", 455, 212);
  link("M740 170V240", "保存|Persist", 740, 212);
  link("M455 317V350");
  link("M740 317V350");
  link("M1074 170V240", "运行|Run", 1074, 212);
  link("M1074 317V350");
  link("M345 280H233", "SSE", 289, 263);
  link("M127 170V240", "快照|Snapshot", 127, 212);
  save(
    "runtime",
    "SDK 提交会话，Worker 认领任务，两个模块共用事务存储|Session and Execution share transactional storage. Workers claim work and run the harness.",
    463,
  );

  boundary(20, 20, 790, 415, "App Server  ·  Node.js", true);
  box(48, 95, 193, "Web Chat", "app");
  box(324, 95, 223, "Durable Runtime", "core");
  box(594, 95, 188, "SQLite", "state");
  box(324, 275, 223, "Agent Worker", "app");
  box(594, 275, 188, "Pi / TypeScript");
  box(48, 275, 193, "本机工具|Local tools");
  box(944, 95, 230, "CLI · SDK · ACP", "app");
  box(944, 275, 230, "Codex / Java", "work");
  link("M241 132H321", "HTTP", 282, 116);
  link("M547 132H591", "", 0, 0, "both");
  link("M944 133H868V65H436V92", "HTTP / SSE", 727, 53);
  link("M435 275V172", "进程内认领|In-process claim", 435, 228);
  link("M547 312H591");
  link("M324 312H244");
  link(
    "M944 312H875V211H510V172",
    "子进程 · HTTP|Child process · HTTP",
    702,
    196,
  );
  text(1059, 392, "可选子进程|Optional child", 19, "#526b84");
  text(400, 397, "内嵌模式|Embedded mode", 19, "#075e55");
  save(
    "app-server",
    "本地单进程内嵌 Worker，按需接入独立子进程|Embedded workers and optional child processes in a local App Server",
    456,
  );

  box(28, 48, 266, "CLI · Web · SDK · ACP", "app");
  box(453, 48, 294, "Gateway", "app");
  box(888, 48, 302, "Control Plane + Console", "app");
  box(453, 232, 294, "Agent Service", "work");
  box(906, 232, 266, "RocketMQ", "bus");
  box(28, 232, 266, "Durable Runtime", "core");
  box(28, 440, 266, "PostgreSQL", "state");
  box(453, 423, 294, "Pi Worker", "work", 61);
  box(453, 507, 294, "Hands Worker", "work", 61);
  box(906, 423, 266, "模型服务|Model API", "app", 61);
  box(906, 507, 266, "MCP · Sandbox", "app", 61);
  link("M294 85H450", "HTTPS", 374, 67);
  link("M747 85H885", "页面 / 管理|UI / admin", 816, 67);
  link("M600 122V229", "会话 / SSE|Sessions / SSE", 600, 184);
  link("M1039 122V229", "授权 / 索引|Grants / index", 1039, 184, "hint both");
  link("M906 269H750", "变更|Changes", 827, 252, "hint both");
  link("M453 269H297", "签名委托|Signed calls", 374, 252);
  link("M161 306V437", "执行状态|State", 161, 379, "both");
  link("M245 306V362H365V454H450", "MQ + HTTP", 366, 345, "both");
  link("M245 306V362H365V538H450", "", 0, 0, "both");
  link("M747 454H903", "推理|Inference", 826, 437);
  link("M747 538H903", "工具|Tools", 826, 521);
  save(
    "cloud",
    "Gateway 将资源与会话流量分开，Runtime 协调受管 Pi 与工具执行器|Gateway routes management and session traffic separately. Runtime coordinates Pi and Hands.",
    599,
  );

  boundary(20, 100, 298, 357, "Durable Runtime", true);
  box(43, 171, 252, "Dispatch", "core");
  box(43, 329, 252, "Worker API", "state");
  boundary(431, 100, 338, 357, "RocketMQ");
  box(455, 161, 290, "turn-ready", "bus", 60);
  box(455, 254, 290, "turn-owner", "bus", 60);
  box(455, 347, 290, "hands-*", "bus", 60);
  box(904, 172, 267, "Pi Worker", "app");
  box(904, 329, 267, "Hands Worker", "app");
  link("M295 196H452", "派发|Publish", 371, 179, "hint");
  link("M294 222H368V284H452", "", 0, 0, "hint");
  link(
    "M294 240H335V377H452",
    "命令 / 结果|Jobs / results",
    383,
    359,
    "hint both",
  );
  link("M745 191H901", "空闲实例|Free slot", 823, 174, "hint");
  link("M745 284H827V229H901", "实例 ID|Instance ID", 824, 313, "hint");
  link("M745 377H901", "执行 ID|Execution ID", 823, 360, "hint both");
  link(
    "M1037 172V59H9V366H40",
    "HTTP  ·  认领 / 续租 / 提交|HTTP  ·  Claim / renew / commit",
    596,
    45,
  );
  link(
    "M1037 403V506H169V406",
    "HTTP  ·  认领 / 授权|HTTP  ·  Claim / authorize",
    599,
    492,
  );
  save(
    "dispatch",
    "普通 Topic 分配可运行的 Turn，LiteTopic 定向控制实例和工具执行|Shared turn delivery, targeted controls and execution-specific tool updates",
    541,
  );

  box(22, 193, 232, "Agent Worker", "app");
  box(388, 193, 246, "Durable Runtime", "core");
  box(388, 38, 246, "应用内工具|Local function");
  box(785, 38, 390, "Connector  →  远程作业|Connector  →  Remote job");
  box(785, 193, 390, "Hands  →  MCP / Sandbox");
  box(785, 348, 390, "已配对设备 / 回调|Paired device / callback");
  box(388, 348, 246, "工具状态|Tool state", "state");
  link("M138 193V75H385", "直接执行|Direct call", 253, 56);
  link("M254 230H385", "调用 / 恢复|Call / resume", 321, 212, "both");
  link("M510 267V345", "执行 ID|Execution ID", 510, 317, "both");
  link("M634 211H694V75H782", "提交 / 查询|Submit / poll", 703, 55, "both");
  link("M634 230H782", "认领 / 结果|Claim / result", 708, 213, "both");
  link("M634 251H694V385H782", "请求 / 响应|Request / reply", 704, 415, "both");
  save(
    "tools",
    "工具可以在应用内、远端服务、Hands 或设备上执行|Tool execution in the worker, a remote service, a separate Hands worker or a device",
    458,
  );

  boundary(355, 25, 484, 432, "Session API  ·  Runtime", true);
  box(25, 109, 200, "Web Chat", "app");
  box(25, 295, 200, "CLI / SDK", "app");
  box(382, 109, 222, "副本 A|Replica A", "core");
  box(382, 295, 222, "副本 B|Replica B", "core");
  box(966, 202, 208, "PostgreSQL", "state");
  box(628, 109, 187, "合并读取|Page reads", "state");
  box(628, 295, 187, "合并读取|Page reads", "state");
  link("M604 146H625");
  link("M604 332H625");
  link("M382 146H228", "快照 / SSE|Snapshot / SSE", 303, 127);
  link("M225 332H379", "续读游标|Last-Event-ID", 303, 314, "both");
  link("M815 146H1070V199", "事件页|Event page", 900, 129, "both");
  link("M815 332H1070V279", "事件页|Event page", 900, 315, "both");
  link("M966 239H493V186", "通知唤醒|Wake hint", 726, 221, "hint");
  link("M493 239V292", "", 0, 0, "hint");
  text(596, 420, "按权限与游标读取|Authorized cursor reads", 19, "#075e55");
  save(
    "subscriptions",
    "订阅者独立保存游标，副本合并授权读取并通过 PostgreSQL 唤醒|Independent client cursors and shared authorized reads across PostgreSQL-backed replicas",
    482,
  );

  box(26, 48, 225, "CLI", "app");
  box(334, 48, 225, "Web Chat", "app");
  box(641, 48, 225, "ACP", "app");
  box(949, 48, 225, "业务应用|Application", "app");
  box(205, 205, 790, "Agent SDK  ·  TypeScript / Java", "core");
  for (const x of [138, 446, 753, 1061]) {
    const to = x < 200 ? 265 : x > 1000 ? 935 : x;
    link(`M${x} 122V157H${to}V202`);
  }
  box(128, 385, 358, "App Server / Runtime", "work");
  box(715, 385, 358, "Cloud Agents · Gateway", "work");
  link("M307 279V382", "local", 307, 338, "both");
  link("M894 279V382", "cloud", 894, 338, "both");
  text(600, 504, "各服务独立保存会话|Separate session stores", 19, "#395e87");
  save(
    "modules",
    "CLI、Web Chat、ACP 和业务应用可选择本地或托管会话|Shared SDK for applications and clients with explicit endpoint selection",
    537,
  );
}
