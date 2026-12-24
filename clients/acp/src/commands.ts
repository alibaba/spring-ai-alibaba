import type { AgentSession, ChatSnapshot, PlacementView } from "@agentrt/agent-sdk";

const specs = [
  ["status", "Show session, pending turns and approvals"],
  ["watch", "Follow an existing turn without resubmission", "[turnId]"],
  ["steer", "Add instructions to an active turn", "<turnId> <message>"],
  ["cancel-turn", "Cancel a running or queued turn", "<turnId>"],
  ["members", "List participants and their roles"],
  [
    "share",
    "Manage access to this session",
    "<member> <viewer|editor|approver|revoke>",
  ],
  [
    "placement",
    "Show execution locations or preview changes",
    "[harness=cloud|deviceId] [toolName=cloud|deviceId]",
  ],
  [
    "confirm-placement",
    "Apply a reviewed placement to future turns",
    "<confirmation>",
  ],
];
export const commands = specs.map(([name, description, hint]) => ({
  name,
  description,
  ...(hint && { input: { hint } }),
}));

type View = PlacementView;
type Draft = {
  view: View;
  harnessDevice: string | null;
  tools: Record<string, string | null>;
  expires: number;
  key: string;
};
const pending = new WeakMap<AgentSession, Draft>();
const revisions = new WeakMap<AgentSession, number>();
export const revision = (session: AgentSession) => revisions.get(session);

const active = (s: string) =>
  ["queued", "running", "waiting", "paused", "canceling"].includes(s);
function status(s: ChatSnapshot) {
  const lines = [
    s.title + " · " + s.sessionId + " · " + s.role,
    "Cursor " + s.cursor,
  ];
  for (const turn of s.turns.filter((t) => active(t.status)))
    lines.push(turn.turnId + " · " + turn.status + " · " + turn.input);
  for (const approval of s.interactions.filter(
    (i) => i.canRespond && i.status === "approval",
  ))
    lines.push(
      "Approval pending · " + approval.name + " · /watch " + approval.turnId,
    );
  return lines.join("\n");
}

async function placement(session: AgentSession, args: string[]) {
  pending.delete(session);
  const view: View = await session.placement();
  revisions.set(session, view.revision);
  const host = session.cloud ? "Cloud Agents" : "Local App Server";
  const lines = [
    "Session stored on " +
      host +
      " · " +
      session.sessionId +
      " · v" +
      view.revision,
  ];
  for (const device of view.devices) {
    lines.push(
      "Online · " +
        device.deviceId +
        " · workspace " +
        device.workspace +
        " · " +
        device.manifest.slice(0, 12) +
        (device.inference ? " · model " + device.modelEndpoint : "") +
        " · tools " +
        device.tools.join(", "),
    );
  }
  if (view.blockers.length)
    lines.push("Switch blocked · " + view.blockers.join(", "));
  if (!session.cloud)
    lines.push(
      "This session stays on the local server. Connect to Cloud Agents for device placement.",
    );
  else if (!view.portable)
    lines.push("Device inference unavailable for this session.");
  const next: Draft = {
    view,
    harnessDevice: view.harnessDevice ?? null,
    tools: { ...view.tools },
    expires: Date.now() + 60000,
    key: crypto.randomUUID(),
  };
  for (const arg of args) {
    const [name, value, ...rest] = arg.split("=");
    if (rest.length || !name || !value)
      throw Error(
        "Expected harness=deviceId or toolName=deviceId. Use cloud for a hosted target.",
      );
    const device = value === "cloud" ? null : value;
    const peer = view.devices.find((d) => d.deviceId === device);
    if (name === "harness") {
      if (device && (!view.portable || !peer?.inference))
        throw Error("Device unavailable for inference");
      next.harnessDevice = device;
    } else {
      if (
        !view.availableTools.includes(name) ||
        (device && !peer?.tools.includes(name))
      )
        throw Error("Unsupported tool or device");
      next.tools[name] = device;
    }
  }
  const machine = view.devices.find((d) => d.deviceId === next.harnessDevice);
  lines.push(
    "Harness · " + view.harness + " → " + (next.harnessDevice ?? host),
    "Model · " +
      (view.model ?? "configured model") +
      " → " +
      (next.harnessDevice
        ? (machine?.modelEndpoint ?? "device offline")
        : host + " configuration"),
  );
  for (const name of view.availableTools)
    lines.push(name + " → " + (next.tools[name] ?? host));
  if (!view.availableTools.length) lines.push("Tools · registered bindings");
  if (session.cloud)
    lines.push(
      "History stays in Cloud Agents. Device inference sends permitted messages and tool results to the selected device and its model service. Device tools use its workspace.",
    );
  if (args.length && session.cloud && !view.blockers.length) {
    pending.set(session, next);
    lines.push(
      "For future turns only. Review the targets, then within one minute run /confirm-placement " +
        next.key,
    );
  }
  return lines.join("\n");
}

// Slash commands are local client actions. They must never become model prompts,
// including expired confirmations and failed/unauthorized operations.
export async function command(
  session: AgentSession,
  input: string,
  follow: (turnId: string) => Promise<unknown>,
  display: (text: string) => void,
) {
  const [keyword, ...args] = input.trim().split(/\s+/);
  const name = keyword.slice(1);
  if (!keyword.startsWith("/") || !commands.some((c) => c.name === name))
    return;
  const [id, ...words] = args;
  switch (name) {
    case "status":
      display(await session.snapshot().then(status));
      break;
    case "watch": {
      const snap = await session.snapshot();
      const turn = id
        ? snap.turns.find((t) => t.turnId === id)
        : snap.turns.find((t) => active(t.status));
      if (!turn)
        throw Error("No matching turn. Use /status to list unfinished work.");
      if (!active(turn.status))
        display(turn.output ?? turn.reason ?? turn.status);
      else return follow(turn.turnId);
      break;
    }
    case "steer":
      if (!id || !words.length) throw Error("Use /steer <turnId> <message>");
      await session.steer(id, words.join(" "));
      display("Added instructions to " + id);
      break;
    case "cancel-turn":
      if (!id || words.length) throw Error("Use /cancel-turn <turnId>");
      await session.cancel(id);
      display("Cancellation requested for " + id);
      break;
    case "members":
      display(
        (await session.members()).items
          .map((m) => m.subject + " · " + m.role)
          .join("\n") || "No other participants.",
      );
      break;
    case "share": {
      const role = words[0];
      if (
        !id ||
        words.length !== 1 ||
        !(
          role === "viewer" ||
          role === "editor" ||
          role === "approver" ||
          role === "revoke"
        )
      )
        throw Error("Use /share <member> <viewer|editor|approver|revoke>");
      await session.share(id, role);
      display("Access updated for " + id);
      break;
    }
    case "placement":
      display(await placement(session, args));
      break;
    case "confirm-placement": {
      const draft = pending.get(session);
      if (
        !draft ||
        draft.key !== id ||
        words.length ||
        draft.expires <= Date.now()
      )
        throw Error(
          "Invalid or expired confirmation. Preview the change with /placement.",
        );
      pending.delete(session);
      const result = await session.configurePlacement(
        draft.view,
        { harnessDevice: draft.harnessDevice, tools: draft.tools },
        draft.key,
      );
      revisions.set(session, result.revision);
      display(
        "Execution location updated for future turns · v" + result.revision,
      );
      break;
    }
  }
  return { stopReason: "end_turn" };
}
