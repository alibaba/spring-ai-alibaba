import {
  check,
  content,
  id,
  obj,
  type Data,
  type SessionTransfer,
  type TransferPreview,
} from "@agentrt/protocol";
import type { Context } from "../shared/context.js";
import { allow, conflict, hash } from "../shared/records.js";
import { hasTurns, requireIdle, completedHistory } from "../execution/index.js";

function safe(value: unknown) {
  const text = content(value, "transfer text", 65536);
  check(
    !/(?:-----BEGIN [A-Z ]*PRIVATE KEY-----|\bBearer\s+\S+|\b(?:api[_-]?key|access[_-]?token|password|authorization|secret)\b["']?\s*[:=]\s*\S+|\bhands_[a-f0-9]{64}\b|\bsk-[a-z0-9_-]{16,})/i.test(
      text,
    ),
    "Review the selection and remove credentials before transferring",
  );
  return text;
}

// Parse from an explicit allowlist. No native messages, ACLs, work leases,
// callbacks or execution instructions are ever imported as executable records.
function validate(raw: Data): TransferPreview {
  const src = obj(raw.source);
  check(
    raw.format === "agentrt.context.v1" &&
      ["cloud", "local"].includes(src.service) &&
      typeof src.sequence === "string" &&
      /^\d{1,20}$/.test(src.sequence),
    "invalid context source",
  );
  check(
    Array.isArray(raw.history) && raw.history.length <= 32,
    "at most 32 completed turns",
  );
  const context: SessionTransfer = {
    format: "agentrt.context.v1",
    source: {
      service: src.service,
      sessionId: id(src.sessionId),
      sequence: src.sequence,
      agentId: id(src.agentId),
      version: id(src.version),
      harness: id(src.harness),
    },
    history: raw.history.map((item: Data) => ({
      turnId: id(obj(item).turnId),
      input: safe(item.input),
      output: safe(item.output),
    })),
  };
  if (raw.summary !== undefined) context.summary = safe(raw.summary);
  if (raw.resources !== undefined) {
    check(
      Array.isArray(raw.resources) && raw.resources.length <= 16,
      "at most 16 selected text resources",
    );
    context.resources = raw.resources.map((item: Data) => ({
      name: id(obj(item).name),
      text: safe(item.text),
    }));
  }
  check(
    context.history.length || context.summary || context.resources?.length,
    "select completed turns, a summary or text resources",
  );
  check(
    Buffer.byteLength(JSON.stringify(context)) <= 96 * 1024,
    "selected context is larger than 96 KiB",
  );
  const digest = hash(context);
  check(hash(raw) === digest, "unsupported transfer fields");
  return { context, digest };
}
async function authorize(c: Context) {
  allow(
    c.role === "owner" &&
      c.actor.subject === c.session.owner &&
      c.permit() === "active" &&
      (await c.canRun(c.actor.subject)),
  );
  await requireIdle(c);
  conflict(
    !(await c.tx.one(
      "SELECT 1 FROM agentrt_members WHERE tenant=? AND sid=? AND subject<>? LIMIT 1",
      ...c.sk,
      c.session.owner,
    )),
    "private session required",
  );
}
export async function exportContext(c: Context, d: Data) {
  await authorize(c);
  const { definition: def } = await c.thread("main");
  const history = await completedHistory(c, d);
  return validate({
    format: "agentrt.context.v1",
    source: {
      sessionId: c.sid,
      service: c.actor.platform ? "cloud" : "local",
      sequence: String(c.seq),
      agentId: def.id,
      version: def.version,
      harness: def.harness,
    },
    history,
    summary: d.summary,
    resources: d.resources,
  });
}
export async function importContext(c: Context, d: Data) {
  allow(
    !c.session.closed &&
      c.role === "owner" &&
      c.session.owner === c.actor.subject &&
      c.permit() === "active",
  );
  return c.once("import", d.requestId, d, async () => {
    await authorize(c);
    const preview = validate(obj(d.context));
    conflict(
      preview.digest === d.confirmedDigest,
      "confirmation does not match preview",
    );
    conflict(
      !c.session.imported &&
        !Object.keys((await c.thread("main")).checkpoint).length &&
        !(await hasTurns(c, false)),
      "only a new session can receive imported context",
    );
    c.session.imported = preview;
    const receipt = {
      sessionId: c.sid,
      source: preview.context.source,
      digest: preview.digest,
    };
    await c.event("session.context_imported", receipt);
    return receipt;
  });
}
