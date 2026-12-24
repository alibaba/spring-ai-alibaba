import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { mkdir, readFile, realpath, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { basename, join, sep } from "node:path";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
import { gzipSync, gunzipSync } from "node:zlib";
import { check, type Data, type ToolRequest } from "@agentrt/protocol";
import type { ModelOptions } from "@agentrt/ts-worker/adapter";

const limit = 16 * 1024 * 1024;
function unpack(state: Data) {
  return gunzipSync(Buffer.from(state.rollout, "base64"), {
    maxOutputLength: limit,
  }).toString("utf8");
}
function pack(text: string) {
  check(Buffer.byteLength(text) <= limit, "Codex rollout too large");
  return gzipSync(text).toString("base64");
}

// Each attempt gets a private CODEX_HOME. Only the lease winner's checkpoint
// travels to a new Worker. A late writer cannot advance the durable Thread.
export async function restore(dir: string, state: Data) {
  const match =
    /^rollout-(\d{4})-(\d\d)-(\d\d)T[\d-]+-([0-9a-f-]{36})\.jsonl$/.exec(
      state.file,
    );
  check(match && match[4] === state.id, "Invalid Codex rollout identity");
  const folder = join(dir, "sessions", ...match.slice(1, 4));
  await mkdir(folder, { recursive: true });
  await writeFile(join(folder, state.file), unpack(state), {
    flag: "wx",
    mode: 0o600,
  });
}
export async function capture(
  dir: string,
  path: string,
  id: string,
  marker: string,
  calls: ToolRequest[],
) {
  const file = await realpath(path);
  check(
    file.startsWith((await realpath(dir)) + sep + "sessions" + sep),
    "Unexpected Codex storage path",
  );
  const raw = await readFile(file, "utf8");
  const header = JSON.parse(raw.slice(0, raw.indexOf("\n")));
  check(
    header.type === "session_meta" && header.payload.id === id,
    "Wrong Codex thread",
  );
  const state = { id, file: basename(file), rollout: pack(raw), marker };
  if (calls.length)
    replaceOutputs(
      state,
      calls.map((c) => ({ callId: c.callId, result: null })),
      true,
    );
  return state;
}

// Only private placeholders from THIS batch may be replaced. Never rewrite
// user input, an older batch or an unrelated native tool record.
export function replaceOutputs(
  state: Data,
  outcomes: Data[],
  validateOnly = false,
) {
  const pending = new Map(outcomes.map((o) => [o.callId, o]));
  const lines = unpack(state)
    .split("\n")
    .map((line) => {
      if (!line.includes(state.marker)) return line;
      const record = JSON.parse(line);
      const { type, payload } = record;
      if (
        type !== "response_item" ||
        payload.type !== "function_call_output" ||
        payload.output !== state.marker
      )
        return line;
      const outcome = pending.get(payload.call_id);
      check(outcome, "Unexpected Codex tool receipt");
      pending.delete(payload.call_id);
      payload.output = JSON.stringify(
        outcome.failed
          ? { failed: true, result: outcome.result }
          : outcome.result,
      );
      return JSON.stringify(record);
    });
  check(!pending.size, "Missing Codex tool receipt");
  if (!validateOnly) state.rollout = pack(lines.join("\n"));
}

// A native turn may issue its tool RPCs serially OR concurrently. Codex asks
// for the next inference only after the whole batch has been acknowledged.
// Use that boundary, never an idle timeout, and never forward a second model
// request before Runtime has committed and applied the batch.
export async function inferenceGate(
  config: ModelOptions,
  names: string[],
  signal: AbortSignal,
  yieldBatch: (input: Data[]) => void,
) {
  const key = randomUUID();
  let sent = false;
  const server = createServer(async (req, res) => {
    try {
      if (
        req.method !== "POST" ||
        req.url !== "/v1/responses" ||
        req.headers.authorization !== "Bearer " + key
      ) {
        res.writeHead(403).end();
        return;
      }
      let size = 0;
      const chunks: Buffer[] = [];
      for await (const chunk of req) {
        size += chunk.length;
        check(size <= limit, "Codex request too large");
        chunks.push(chunk);
      }
      const body = JSON.parse(Buffer.concat(chunks).toString());
      if (sent) {
        yieldBatch(body.input);
        return;
      }
      sent = true;
      // Keep the native sandbox's built-ins out of the model's tool surface.
      body.tools = body.tools?.filter(
        (t: Data) => t.type === "function" && names.includes(t.name),
      );
      const upstream = await fetch(
        config.baseURL.replace(/\/$/, "") + "/responses",
        {
          method: "POST",
          body: JSON.stringify(body),
          redirect: "error",
          signal,
          headers: {
            "content-type": "application/json",
            accept: "text/event-stream",
            authorization: "Bearer " + config.apiKey,
          },
        },
      );
      check(upstream.body, "No Responses body");
      res.writeHead(upstream.status, {
        "content-type":
          upstream.headers.get("content-type") ?? "text/event-stream",
      });
      await pipeline(
        Readable.fromWeb(
          upstream.body as Parameters<typeof Readable.fromWeb>[0],
        ),
        res,
        { signal },
      );
    } catch {
      if (!res.headersSent) res.writeHead(502);
      res.end();
    }
  });
  server.listen(0, "127.0.0.1");
  await once(server, "listening");
  const addr = server.address();
  check(addr && typeof addr === "object", "Codex gate unavailable");
  return {
    key,
    url: "http://127.0.0.1:" + addr.port + "/v1",
    close() {
      server.close();
      server.closeAllConnections();
    },
  };
}
