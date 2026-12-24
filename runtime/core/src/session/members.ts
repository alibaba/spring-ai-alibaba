import { check, id, type Data } from "@agentrt/protocol";
import { Context } from "../shared/context.js";
import { conflict, allow } from "../shared/records.js";

export async function membership(c: Context, op: string, d: Data) {
  const { role, tx, sk } = c;
  if (op === "members") {
    allow(role === "owner");
    return {
      items: await tx.rows(
        "SELECT subject,role FROM agentrt_members WHERE tenant=? AND sid=? ORDER BY subject",
        ...sk,
      ),
    };
  }

  allow(role === "owner");
  const subject = id(d.subject, "subject");
  conflict(subject !== c.session.owner, "cannot change owner");
  check(
    ["viewer", "editor", "approver", "revoke"].includes(d.role),
    "invalid role",
  );
  return c.once("share", d.requestId, d, async () => {
    const placement = c.session.placement;
    if (d.role !== "revoke" && placement)
      conflict(
        !placement.harnessDevice && !Object.keys(placement.tools).length,
        "Unbind personal devices before sharing a session",
      );
    if (d.role === "revoke")
      await tx.exec(
        "DELETE FROM agentrt_members WHERE tenant=? AND sid=? AND subject=?",
        ...sk,
        subject,
      );
    else
      await tx.exec(
        "INSERT INTO agentrt_members(tenant,sid,subject,role) VALUES(?,?,?,?) ON CONFLICT(tenant,sid,subject) DO UPDATE SET role=excluded.role",
        ...sk,
        subject,
        d.role,
      );
    await c.event("session.members_changed", { subject, role: d.role });
    return { subject, role: d.role };
  });
}
