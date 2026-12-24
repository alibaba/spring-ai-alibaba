// Generate only the credentials needed by the local Runtime and its two Worker roles.
import { randomBytes } from "node:crypto";
import { writeFileSync, existsSync } from "node:fs";
import { modelRoute } from "./model-routes.mjs";
const file = process.argv[2];
if (!file) throw Error("Specify an output environment file");
const connection = JSON.parse(
  process.env.MANAGED_DURABLE_MODEL_BINDINGS,
).fixture;
if (!connection || connection.api !== "openai-completions")
  throw Error("Local fixture binding required");
if (!existsSync(file)) {
  const key = () => randomBytes(32).toString("hex");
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
