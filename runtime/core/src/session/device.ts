import {
  Fault,
  check,
  id,
  obj,
  type Data,
  type Definition,
  type PlacementView,
  type ExecutionPlacement,
} from "@agentrt/protocol";
import type { Context } from "../shared/context.js";
import {
  allow,
  conflict,
  hash,
  deviceTarget,
  peerSubject,
} from "../shared/records.js";
import { hasTurns, requireIdle, worker, hands } from "../execution/index.js";

type Peer = PlacementView["devices"][number];
const subject = (c: Context) => peerSubject(c.sk, c.session.owner);
const target = (c: Context, deviceId: string) =>
  deviceTarget(c.sk, c.session.owner, deviceId);
const identity = (p: Peer) =>
  hash([
    p.deviceId,
    p.workspace,
    p.manifest,
    p.tools,
    p.inference,
    p.modelEndpoint ?? null,
  ]);
const isPrivate = (c: Context) =>
  !!c.actor.platform &&
  c.actor.subject === c.session.owner &&
  c.role === "owner";
function options(def: Definition) {
  return def.tools
    .filter(
      (t) =>
        t.route === "hands" &&
        t.metadata?.portable === true &&
        !t.credentialRef &&
        !t.manifest &&
        !t.completionSubject,
    )
    .map((t) => t.name);
}
async function peers(c: Context): Promise<Peer[]> {
  const rows = await c.tx.rows(
    "SELECT payload,expires FROM agentrt_devices WHERE tenant=? AND subject=? AND expires>? ORDER BY target",
    c.tenant,
    subject(c),
    c.now,
  );
  return rows.map((r) => ({
    ...JSON.parse(r.payload),
    expires: Number(r.expires),
  }));
}
export async function placement(c: Context): Promise<PlacementView> {
  allow(c.role === "owner");
  const th = await c.thread("main"),
    def = th.definition;
  const current = c.session.placement ?? { revision: 0, tools: {} };
  const accessible = isPrivate(c) && def.metadata?.personalExecution === true;
  const devices = accessible ? await peers(c) : [];
  const blockers: string[] = [];
  if (c.session.closed || th.closed) blockers.push("closed");
  if (c.permit() !== "active") blockers.push("authorization_required");
  if (await hasTurns(c, true)) blockers.push("unfinished_turns");
  if (
    await c.tx.one(
      "SELECT 1 FROM agentrt_members WHERE tenant=? AND sid=? AND subject<>? LIMIT 1",
      ...c.sk,
      c.session.owner,
    )
  )
    blockers.push("shared_session");
  const adapter = c.tx.deviceAdapters?.get(def.harness);
  const deviceStatus = Object.fromEntries<"online" | "offline" | "changed">(
    Object.entries(c.session.peerBindings ?? {}).map(([key, saved]) => {
      const peer = devices.find((p) => p.deviceId === key);
      return [
        key,
        !peer ? "offline" : identity(peer) !== saved ? "changed" : "online",
      ];
    }),
  );
  let inferenceBlocked: PlacementView["inferenceBlocked"];
  const supported =
    accessible &&
    !!adapter &&
    adapter.version === def.metadata?.harnessVersion &&
    def.modelExecution !== "worker" &&
    !def.tools.some((t) => t.route === "local");
  if (supported) {
    if (def.metadata?.knowledge) inferenceBlocked = "private_context";
    else
      try {
        adapter.validate(th.checkpoint, def);
      } catch (error) {
        if (!(error instanceof Fault && error.status === 400)) throw error;
        inferenceBlocked = "incompatible_checkpoint";
      }
  }
  return {
    ...current,
    harness: def.harness,
    model: def.model,
    stateVersion: def.stateVersion,
    definitionVersion: def.version,
    capabilities: {
      protocol: "agentrt.v1",
      contextFormat: "agentrt.context.v1",
      service: c.actor.platform ? "cloud" : "local",
      deviceExecution: accessible,
      harnessVersion: def.metadata?.harnessVersion,
    },
    deviceStatus,
    inferenceBlocked,
    portable: supported && !inferenceBlocked,
    availableTools: accessible ? options(def) : [],
    devices,
    blockers,
  };
}
export async function configurePlacement(c: Context, d: Data) {
  allow(isPrivate(c));
  return c.once("placement", d.requestId, d, async () => {
    const view = await placement(c);
    allow(view.capabilities?.deviceExecution);
    conflict(!view.blockers.length, view.blockers.join(", "));
    conflict(
      d.expectedPlacementRevision === view.revision,
      "execution placement changed",
    );
    await requireIdle(c);
    const next: ExecutionPlacement = { revision: view.revision + 1, tools: {} };
    const bindings: Record<string, string> = {};
    const bind = (raw: unknown) => {
      const value = id(raw, "deviceId");
      const peer = view.devices.find((p) => p.deviceId === value);
      conflict(peer, "selected device is offline");
      conflict(
        obj(d.confirmDevices)[value] === identity(peer),
        "device configuration changed",
      );
      bindings[value] = identity(peer);
      return peer;
    };
    if (d.harnessDevice !== null) {
      const peer = bind(d.harnessDevice);
      conflict(
        view.portable && peer.inference,
        "incompatible execution device",
      );
      next.harnessDevice = peer.deviceId;
    }
    for (const [name, raw] of Object.entries(obj(d.tools))) {
      const peer = bind(raw);
      conflict(
        view.availableTools.includes(name) && peer.tools.includes(name),
        "tool unavailable at selected device",
      );
      next.tools[name] = peer.deviceId;
    }
    c.session.placement = next;
    c.session.peerBindings = bindings;
    await c.event("session.placement_changed", {
      ...next,
      subject: c.actor.subject,
    });
    return next;
  });
}
async function heartbeat(
  c: Context,
  d: Data,
  def: Definition,
  deviceId: string,
  lease: number,
) {
  const tools = options(def).filter(
    (name) => Array.isArray(d.tools) && d.tools.includes(name),
  );
  const version = c.tx.deviceAdapters?.get(def.harness)?.version;
  const inference =
    !!version &&
    d.harness === def.harness &&
    d.stateVersion === def.stateVersion &&
    d.harnessVersion === version &&
    version === def.metadata?.harnessVersion;
  check(
    typeof d.manifest === "string" && /^[a-f0-9]{64}$/.test(d.manifest),
    "workspace manifest required",
  );
  const workspace = id(d.workspace);
  const peer: Peer = {
    confirmation: "",
    deviceId,
    tools,
    inference,
    workspace,
    manifest: d.manifest,
    expires: c.now + lease * 2,
  };
  if (inference) {
    check(
      typeof d.modelEndpoint === "string" && URL.canParse(d.modelEndpoint),
      "model endpoint required",
    );
    const url = new URL(d.modelEndpoint);
    check(
      ["http:", "https:"].includes(url.protocol) &&
        !url.username &&
        !url.password &&
        !url.search &&
        !url.hash &&
        url.origin === d.modelEndpoint,
      "supply only the model service origin",
    );
    peer.modelEndpoint = url.origin;
  }
  await c.tx.exec(
    "INSERT INTO agentrt_devices(tenant,target,subject,expires,payload) VALUES(?,?,?,?,?) ON CONFLICT(tenant,target) DO UPDATE SET subject=excluded.subject,expires=excluded.expires,payload=excluded.payload",
    c.tenant,
    target(c, deviceId),
    subject(c),
    peer.expires,
    JSON.stringify({ ...peer, confirmation: identity(peer) }),
  );
  return {
    leaseMs: lease,
    revision: c.session.placement?.revision ?? 0,
    tools: peer.tools,
    inference,
    definitionVersion: def.version,
  };
}

export async function device(c: Context, d: Data): Promise<Data> {
  allow(isPrivate(c) && !c.session.closed);
  const th = await c.thread("main"),
    def = th.definition;
  allow(!th.closed && def.metadata?.personalExecution === true);
  const lease = c.tx.leaseMs!,
    deviceId = id(d.deviceId);
  if (d.channel === "heartbeat") return heartbeat(c, d, def, deviceId, lease);
  const current = c.session.placement;
  const method = id(d.method);
  const peer = (await peers(c)).find((p) => p.deviceId === deviceId);
  conflict(peer, "device heartbeat required");
  if (!current || !Object.hasOwn(c.session.peerBindings ?? {}, deviceId)) {
    if (method === "claim") return {};
    allow(false);
  }
  conflict(
    identity(peer) === c.session.peerBindings?.[deviceId] &&
      current.revision === d.placementRevision,
    "device configuration changed",
  );
  const key = target(c, deviceId);
  if (d.channel === "hands") {
    allow(["claim", "renew", "observe"].includes(method));
    const assigned = Object.keys(current.tools).filter(
      (n) => current.tools[n] === deviceId,
    );
    if (!assigned.length && method === "claim") return {};
    allow(
      assigned.length && assigned.every((name) => peer.tools.includes(name)),
    );
    if (method === "observe") {
      allow(["succeeded", "failed", "unknown", "canceled"].includes(d.status));
      check(
        !d.usage &&
          !d.handle &&
          JSON.stringify(d.result ?? null).length <= 1024 * 128,
        "invalid device receipt",
      );
    }
    const result: Data = await hands(
      c.tx,
      {
        kind: "hands",
        tenant: c.tenant,
        subject: key,
        target: key,
        owner: c.session.owner,
      },
      method,
      d,
      lease,
      true,
    );
    if (result.job) {
      const {
        sessionId,
        executionId,
        action,
        name,
        args,
        deadline,
        iteration,
      } = result.job;
      allow(sessionId === c.sid && assigned.includes(name));
      return {
        job: {
          sessionId,
          executionId,
          action,
          name,
          args,
          deadline,
          iteration,
        },
      };
    }
    return result;
  }
  allow(
    d.channel === "model" &&
      ["claim", "renew", "preview", "commit"].includes(method),
  );
  if (method === "claim" && current.harnessDevice !== deviceId) return {};
  allow(current.harnessDevice === deviceId && peer.inference);
  const adapter = c.tx.deviceAdapters?.get(def.harness);
  allow(adapter && adapter.version === def.metadata?.harnessVersion);
  if (method === "commit") {
    check(d.kind === "response" || d.kind === "fail", "invalid device commit");
    check(
      ![
        "checkpoint",
        "appState",
        "stateChange",
        "rawResponse",
        "results",
        "programStep",
      ].some((k) => Object.hasOwn(d, k)),
      "device cannot supply private state",
    );
  }
  const result: Data = await worker(
    c.tx,
    {
      kind: "worker",
      tenant: c.tenant,
      subject: key,
      workerRole: "model",
      harnesses: [def.harness],
      agentIds: [def.id],
      definitionVersions: [def.version],
      queues: [def.queue ?? "default"],
      modelRoutes: def.modelRoute ? [def.modelRoute] : undefined,
      capabilities: def.requiredCapabilities,
    },
    method,
    method === "claim"
      ? { harness: def.harness, stateVersion: def.stateVersion }
      : d,
    lease,
    { sid: c.sid, deviceId, project: adapter.project, accept: adapter.accept },
  );
  return result;
}
