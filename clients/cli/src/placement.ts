import { createHash } from "node:crypto";
import { AgentSession, type ManagedSession } from "@agentrt/agent-sdk";
import { canonical } from "@agentrt/runtime-sdk";

type Flags = {
  revision?: string;
  confirm?: string;
  yes?: boolean;
  request?: string;
};

export async function placement(
  session: ManagedSession,
  args: string[],
  flags: Flags,
) {
  const view = await session.placement();
  if (!args.length) return { authority: "cloud", ...view };
  const reset = args[0] === "cloud" && args.length === 1;
  const harness = args[0] === "harness" && args.length === 2;
  if (!reset && !harness && (args[0] !== "tool" || args.length !== 3))
    throw Error(
      "Use placement cloud, placement harness cloud|ID or placement tool NAME cloud|ID",
    );
  const target = args.at(-1) === "cloud" ? null : args.at(-1)!;
  const tools = reset ? {} : { ...view.tools };
  if (!harness && !reset) {
    const name = args[1];
    if (!view.availableTools.includes(name))
      throw Error("Tool cannot move to a device");
    if (target === null) delete tools[name];
    else tools[name] = target;
  }
  const harnessDevice =
    reset || harness ? target : (view.harnessDevice ?? null);
  const next = { harnessDevice, tools };
  const blockers = [...view.blockers];
  // Bind every retained device too. A new heartbeat only changes the expiry.
  const selected = new Set(Object.values(tools));
  if (harnessDevice) selected.add(harnessDevice);
  const devices = [...selected].sort().map((id) => {
    const peer = view.devices.find((d) => d.deviceId === id);
    if (!peer) {
      blockers.push("Offline device: " + id);
      return { deviceId: id };
    }
    if (id === harnessDevice && !(view.portable && peer.inference))
      blockers.push("Incompatible inference device: " + id);
    for (const [name, device] of Object.entries(tools))
      if (device === id && !peer.tools.includes(name))
        blockers.push("Unavailable tool: " + name);
    const { expires: _, ...identity } = peer;
    return { ...identity, tools: [...peer.tools].sort() };
  });
  const scope = new AgentSession(session);
  const preview = {
    ...scope.reference(),
    authority: "cloud",
    revision: view.revision,
    definitionVersion: view.definitionVersion,
    harness: view.harness,
    stateVersion: view.stateVersion,
    model: view.model,
    current: { harnessDevice: view.harnessDevice ?? null, tools: view.tools },
    change: args,
    next,
    devices,
    blockers,
    notice:
      "History stays in Cloud Agents. Device inference sends authorized messages and tool results to the device and its model service. Device tools use the paired workspace.",
  };
  const digest = createHash("sha256")
    .update(canonical([await scope.streamScope("placement"), preview]))
    .digest("hex");
  if (!flags.yes && flags.confirm === undefined && flags.revision === undefined)
    return blockers.length
      ? preview
      : {
          ...preview,
          digest,
          apply: `--revision ${view.revision} --confirm ${digest} --yes`,
        };
  if (blockers.length) throw Error(blockers.join(", "));
  if (
    !flags.yes ||
    flags.confirm !== digest ||
    flags.revision !== String(view.revision)
  )
    throw Error(
      "Missing or changed placement confirmation. Preview the target again, then repeat with --revision N --confirm DIGEST --yes.",
    );
  // Keep the original view's confirmations for the final server-side check.
  return session.configurePlacement(
    view,
    reset
      ? {
          harnessDevice: null,
          tools: Object.fromEntries(
            Object.keys(view.tools).map((name) => [name, null]),
          ),
        }
      : harness
        ? { harnessDevice }
        : { tools: { [args[1]]: target } },
    flags.request,
  );
}
