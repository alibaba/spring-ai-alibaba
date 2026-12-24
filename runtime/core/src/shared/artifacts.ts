import { createHash } from "node:crypto";
import {
  id,
  check,
  content,
  type Artifact,
  type Data,
} from "@agentrt/protocol";
import { Context } from "./context.js";
import { found, uuid } from "./records.js";

export async function artifactList(
  c: Context,
  threadId?: string,
  limit?: number,
): Promise<Artifact[]> {
  const thread = c.tx.pg
    ? "metadata::json->>'threadId'"
    : "json_extract(metadata,'$.threadId')";
  const scope = threadId ? ` AND (${thread} IS NULL OR ${thread}=?)` : "";
  const rows = await c.tx.rows(
    "SELECT metadata FROM agentrt_artifacts WHERE tenant=? AND sid=?" +
      scope +
      " ORDER BY created DESC,artifact_id DESC" +
      (limit ? " LIMIT ?" : ""),
    ...c.sk,
    ...(threadId ? [threadId] : []),
    ...(limit ? [limit] : []),
  );
  return rows.map((row) => JSON.parse(row.metadata));
}

export async function upload(
  c: Context,
  d: Data,
  turn?: { turnId: string; threadId: string; subject: string },
) {
  const name = content(d.name, "file name", 200);
  check(
    !/[\\/\x00-\x1f\x7f]/.test(name) && name !== "." && name !== "..",
    "invalid file name",
  );
  check(
    typeof d.base64 === "string" && d.base64.length <= 2800000,
    "file too large",
    "TOO_LARGE",
    413,
  );
  const data = Buffer.from(d.base64, "base64");
  check(
    data.toString("base64") === d.base64 && data.length <= 2097152,
    "expected canonical base64, up to 2 MiB",
  );
  const sha256 = createHash("sha256").update(data).digest("hex");
  return c.once(
    "upload",
    d.requestId,
    { name, sha256, turnId: turn?.turnId },
    async () => {
      const meta = {
        artifactId: uuid(),
        sessionId: c.sid,
        turnId: turn?.turnId,
        threadId: turn?.threadId,
        subject: turn?.subject ?? c.actor.subject,
        name,
        sha256,
        bytes: data.length,
        createdAt: c.now,
      };
      await c.tx.exec(
        "INSERT INTO agentrt_artifacts(tenant,sid,artifact_id,created,metadata,body) VALUES(?,?,?,?,?,?)",
        ...c.sk,
        meta.artifactId,
        meta.createdAt,
        JSON.stringify(meta),
        d.base64,
      );
      await c.event("artifact.created", meta, turn);
      return meta;
    },
  );
}
export async function download(c: Context, d: Data) {
  const row = found(
    await c.tx.one(
      "SELECT metadata,body FROM agentrt_artifacts WHERE tenant=? AND sid=? AND artifact_id=?",
      ...c.sk,
      id(d.artifactId),
    ),
  );
  const meta = JSON.parse(row.metadata);
  let base64 = row.body;
  if (base64.startsWith("@")) {
    check(c.tx.objects, "Object storage required", "UNAVAILABLE", 503);
    const raw = await c.tx.objects.read(base64.slice(1));
    check(
      raw.byteLength === meta.bytes &&
        createHash("sha256").update(raw).digest("hex") === meta.sha256,
      "Artifact hash mismatch",
      "INTEGRITY",
      502,
    );
    base64 = Buffer.from(raw).toString("base64");
  }
  return { ...meta, base64 };
}
