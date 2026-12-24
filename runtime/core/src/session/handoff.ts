import { check, id, type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { conflict, allow } from "../shared/records.js";
import { requireIdle } from "../execution/index.js";

export async function handoff(c: Context, d: Data) {
  const { tx, role, actor: p } = c;
  allow(role === "owner" && !c.session.closed);
  return c.once("handoff", d.requestId, d, async () => {
    const from = id(d.from),
      to = id(d.to),
      workspace = id(d.workspace);
    conflict(
      from !== to &&
        !to.startsWith("personal:") &&
        !from.startsWith("personal:"),
    );
    await requireIdle(c);
    const read = async (target: string) => {
      const row = await tx.one(
        "SELECT payload FROM agentrt_devices WHERE tenant=? AND target=? AND expires>?",
        p.tenant,
        target,
        c.now,
      );
      conflict(row, "both devices must be connected");
      const state = JSON.parse(row.payload);
      conflict(
        (!state.owner || state.owner === p.subject) &&
          state.workspace === workspace &&
          state.manifest === d.manifest,
        "workspace revision not synchronized",
      );
      return state;
    };
    check(
      typeof d.manifest === "string" && /^[0-9a-f]{64}$/.test(d.manifest),
      "a SHA-256 workspace manifest is required",
    );
    await read(from);
    const next = await read(to);
    const th = await c.thread("main");
    const current = (c.session.devices ??= {});
    const changed = th.definition.tools.filter(
      (b) =>
        b.route === "hands" &&
        b.workspace === workspace &&
        (current[b.name] ?? b.target) === from,
    );
    conflict(
      changed.length && changed.every((b) => next.tools.includes(b.name)),
      "incompatible tool bindings",
    );
    for (const b of changed) {
      current[b.name] = to;
      (c.session.manifests ??= {})[b.name] = d.manifest;
    }
    await c.event("session.handoff", {
      from,
      to,
      workspace,
      manifest: d.manifest,
    });
    return { target: to, tools: changed.map((b) => b.name) };
  });
}
