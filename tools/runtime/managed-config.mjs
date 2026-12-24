// Generate only the credentials needed by the local Runtime and its two Worker roles.
import { randomBytes } from "node:crypto";
import {
  writeFileSync,
  existsSync,
  appendFileSync,
  readFileSync,
} from "node:fs";
import { parseEnv } from "node:util";
import { modelRoute } from "./model-routes.mjs";
const file = process.argv[2];
if (!file) throw Error("Specify an output environment file");
const connection = JSON.parse(
  process.env.MANAGED_DURABLE_MODEL_BINDINGS,
).fixture;
if (!connection || connection.api !== "openai-completions")
  throw Error("Local fixture binding required");
const key = () => randomBytes(32).toString("hex");
if (existsSync(file)) {
  const env = parseEnv(readFileSync(file, "utf8"));
  const additions = Object.entries({
    AGENTRT_WORKER_TOKEN: key(),
    AGENTRT_MODEL_ROUTE: modelRoute(connection),
    AGENTRT_MODEL: connection.id,
  }).filter(([name]) => !(name in env));
  if (additions.length)
    appendFileSync(
      file,
      "\n" + additions.map(([k, v]) => k + "=" + v).join("\n") + "\n",
    );
} else {
  writeFileSync(
    file,
    [
      "MANAGED_AGENTS_RUNTIME_KEY=" + key(),
      "MANAGED_AGENTS_RUNTIME_HANDS_TOKEN=" + key(),
      "AGENTRT_WORKER_TOKEN=" + key(),
      "AGENTRT_MODEL_ROUTE=" + modelRoute(connection),
      "AGENTRT_MODEL=" + connection.id,
      "OPENAI_BASE_URL=" + connection.baseUrl,
      "",
    ].join("\n"),
    { flag: "wx", mode: 0o600 },
  );
}
