import { parseArgs } from "node:util";
import { readFileSync, writeFileSync } from "node:fs";
import { connectProfile, connection } from "@agentrt/agent-sdk/node";
import type { TransferPreview } from "@agentrt/agent-sdk";
const help = `agentrt transfer export SESSION --out NEW_FILE [--last N | --turn ID ... | --summary-only] [--summary TEXT] [--text NAME=FILE ...] [--mode local|cloud] [--url URL]
agentrt transfer inspect FILE
agentrt transfer import FILE --agent ID --confirm DIGEST --request ID [--mode local|cloud] [--url URL]
Exported text can be sensitive. Inspect the entire preview before importing at the destination.
Import creates a linked session. No Turn or tool starts until you submit a new request.`;
export async function transfer(args: string[]) {
  const {
    values: v,
    positionals: [action, source],
  } = parseArgs({
    args,
    allowPositionals: true,
    options: {
      mode: { type: "string" },
      url: { type: "string" },
      agent: { type: "string" },
      out: { type: "string" },
      last: { type: "string" },
      summary: { type: "string" },
      "summary-only": { type: "boolean" },
      text: { type: "string", multiple: true },
      turn: { type: "string", multiple: true },
      confirm: { type: "string" },
      request: { type: "string" },
      help: { type: "boolean" },
    },
  });
  if (v.help || !action) return console.log(help);
  if (!source) throw Error(help);
  if (action === "inspect") {
    console.log(
      JSON.stringify(JSON.parse(readFileSync(source, "utf8")), null, 2),
    );
    return;
  }
  const config = connection(v.mode, v.url);
  const client = await connectProfile(config);
  if (action === "export" && v.out) {
    if (Number(!!v.last) + Number(!!v.turn) + Number(!!v["summary-only"]) > 1)
      throw Error(help);
    const resources = v.text?.map((entry) => {
      const i = entry.indexOf("=");
      if (i < 1) throw Error("Use --text NAME=FILE");
      return {
        name: entry.slice(0, i),
        text: readFileSync(entry.slice(i + 1), "utf8"),
      };
    });
    const preview = await client.open(source).exportContext({
      limit: v.last ? Number(v.last) : undefined,
      turnIds: v["summary-only"] ? [] : v.turn,
      summary: v.summary,
      resources,
    });
    writeFileSync(v.out, JSON.stringify(preview, null, 2) + "\n", {
      flag: "wx",
      mode: 0o600,
    });
    console.log(
      JSON.stringify({
        file: v.out,
        turns: preview.context.history.length,
        source: preview.context.source,
        review: "agentrt transfer inspect " + v.out,
      }),
    );
    return;
  }
  if (action === "import" && v.confirm && v.request && v.agent) {
    const preview: TransferPreview = JSON.parse(readFileSync(source, "utf8"));
    const result = await client.importSession(preview, {
      agentId: v.agent,
      requestId: v.request,
      confirmedDigest: v.confirm,
    });
    console.log(
      JSON.stringify({
        sessionId: result.sessionId,
        mode: config.mode,
        endpoint: config.endpoint,
        origin: preview.context.source,
      }),
    );
    return;
  }
  throw Error(help);
}
