import { createHash } from "node:crypto";
import { pathToFileURL } from "node:url";

// Only the opaque routing key crosses the platform boundary. Keep the actual endpoint and key local.
export function modelRoute(model) {
  const parts = ["provider", "api", "id", "baseUrl", "credentialEnv"].map(
    (k) => model[k] ?? "",
  );
  if (parts.some((x) => typeof x !== "string" || x.includes("\0")))
    throw Error("Invalid model binding");
  return createHash("sha256").update(parts.join("\0")).digest("hex");
}

if (
  process.argv[1] &&
  import.meta.url === pathToFileURL(process.argv[1]).href
) {
  const bindings = JSON.parse(process.env.MANAGED_DURABLE_MODEL_BINDINGS);
  console.log(
    JSON.stringify(
      Object.fromEntries(
        Object.entries(bindings).map(([name, model]) => [
          name,
          modelRoute(model),
        ]),
      ),
      null,
      2,
    ),
  );
}
