// Copyright 2024-2026 the original author or authors. Apache-2.0.
// Accept a resolved Compose configuration on stdin. Never print a credential,
// an endpoint or the source JSON, even on parse failure.
import { readFileSync } from "node:fs";
import { pathToFileURL } from "node:url";
import { modelRoute } from "../../tools/runtime/model-routes.mjs";

function requireField(condition, message) {
  if (!condition) throw new Error(message);
}
function decode(text) {
  try {
    return JSON.parse(text);
  } catch {
    throw new Error(
      "Invalid or missing JSON in managed deployment configuration",
    );
  }
}

export function checkPiConfig(config) {
  const spec = config?.services;
  const service = spec?.["agent-service"]?.environment;
  const worker = spec?.["agent-worker"];
  const runtime = spec?.runtime?.environment;
  const hands = spec?.["tool-worker"]?.environment;
  requireField(
    service && worker?.environment && runtime && hands,
    "Missing managed platform services",
  );
  const env = worker.environment;
  const replicas = worker.deploy?.replicas ?? 1;
  requireField(
    Number.isSafeInteger(replicas) && replicas > 0,
    "Invalid Pi replica count",
  );
  const admission = service.MANAGED_AGENTS_RUNTIME_ADMISSION ?? "active";
  requireField(
    ["active", "drain"].includes(admission),
    "Invalid admission mode",
  );
  requireField(
    service.MANAGED_AGENTS_RUNTIME_HARNESS === "pi" &&
      service.MANAGED_AGENTS_RUNTIME_HARNESSES === "pi",
    "Agent Service must only use Pi",
  );
  for (const component of Object.values(spec)) {
    const settings = component?.environment ?? {};
    for (const name of ["AGENTRT_HARNESS", "AGENTRT_HARNESSES"])
      requireField(
        !(name in settings) || settings[name] === "pi",
        "Mixed Harness deployment",
      );
    if (component !== worker)
      requireField(
        !settings.OPENAI_API_KEY &&
          !settings.MANAGED_MODEL_API_KEY &&
          !settings.DASHSCOPE_API_KEY,
        "Model credentials must stay on the Pi Worker",
      );
  }
  requireField(
    env.AGENTRT_HARNESS === "pi" && env.AGENTRT_HARNESSES === "pi",
    "Worker must only serve Pi",
  );
  requireField(
    env.OPENAI_API_KEY && env.OPENAI_BASE_URL && env.AGENTRT_MODEL,
    "Missing Worker model connection",
  );
  requireField(
    !env.AGENTRT_PLATFORM_KEY &&
      !env.MANAGED_AGENTS_RUNTIME_KEY &&
      !env.MANAGED_AGENTS_RUNTIME_HANDS_TOKEN,
    "Worker cannot hold platform or Hands credentials",
  );
  const key = service.MANAGED_AGENTS_RUNTIME_KEY;
  requireField(
    key?.length >= 32 && key === runtime.AGENTRT_PLATFORM_KEY,
    "Runtime platform key mismatch",
  );
  const tokens = decode(runtime.AGENTRT_CONFIG_JSON)?.tokens;
  const identity = tokens?.[env.AGENTRT_TOKEN];
  const tool = tokens?.[hands.MANAGED_AGENTS_RUNTIME_HANDS_TOKEN];
  requireField(
    env.AGENTRT_TOKEN &&
      identity?.kind === "worker" &&
      identity.subject &&
      identity.tenant &&
      identity.harnesses?.length === 1 &&
      identity.harnesses[0] === "pi",
    "Worker token must only authorize Pi",
  );
  requireField(
    hands.MANAGED_AGENTS_RUNTIME_HANDS_TOKEN &&
      tool?.kind === "hands" &&
      tool.tenant === identity.tenant &&
      tool.target === service.MANAGED_AGENTS_RUNTIME_HANDS,
    "Hands target or tenant mismatch",
  );
  for (const candidate of Object.values(tokens)) {
    if (candidate?.kind !== "worker" || candidate.tenant !== identity.tenant)
      continue;
    requireField(
      candidate.harnesses?.length === 1 && candidate.harnesses[0] === "pi",
      "Mixed Harness credentials in the managed tenant",
    );
  }
  if (
    [runtime, env, hands].some(
      (component) => component?.AGENTRT_DISPATCH === "rocketmq",
    )
  ) {
    requireField(
      [runtime, env, hands].every(
        (component) => component?.AGENTRT_DISPATCH === "rocketmq",
      ) &&
        identity.dispatch === "rocketmq" &&
        tool.dispatch === "rocketmq",
      "All managed execution roles must use directed dispatch",
    );
    requireField(
      env.AGENTRT_ROCKETMQ &&
        env.AGENTRT_ROCKETMQ === runtime.AGENTRT_ROCKETMQ &&
        runtime.AGENTRT_ROCKETMQ === hands.MANAGED_DURABLE_MQ_ENDPOINT &&
        env.AGENTRT_ROCKETMQ_TLS === runtime.AGENTRT_ROCKETMQ_TLS &&
        runtime.AGENTRT_ROCKETMQ_TLS === hands.MANAGED_DURABLE_MQ_TLS &&
        env.AGENTRT_MQ_NAMESPACE &&
        env.AGENTRT_MQ_NAMESPACE === runtime.AGENTRT_MQ_NAMESPACE &&
        runtime.AGENTRT_MQ_NAMESPACE === hands.MANAGED_DURABLE_MQ_NAMESPACE,
      "Worker MQ topology mismatch",
    );
  }
  const credentials = [
    key,
    env.AGENTRT_TOKEN,
    hands.MANAGED_AGENTS_RUNTIME_HANDS_TOKEN,
    env.OPENAI_API_KEY,
  ];
  requireField(
    new Set(credentials).size === credentials.length,
    "Credentials must be role-specific",
  );
  const catalog = Object.values(
    decode(service.MANAGED_DURABLE_MODEL_BINDINGS) ?? {},
  );
  requireField(
    catalog.length &&
      catalog.every(
        (model) =>
          model?.api === "openai-completions" &&
          !model.apiKey &&
          !model.api_key,
      ),
    "Agent Service requires Pi model metadata without credentials",
  );
  const routes = new Set(
    catalog
      .filter(
        (m) =>
          m.api === "openai-completions" &&
          m.id === env.AGENTRT_MODEL &&
          (!m.baseUrl || m.baseUrl === env.OPENAI_BASE_URL),
      )
      .map(modelRoute),
  );
  requireField(
    identity.modelRoutes?.length > 0 &&
      identity.modelRoutes.every((id) => routes.has(id)),
    "Pi model route is not in the Agent Service catalog or does not match the Worker",
  );
  return {
    harness: "pi",
    admission,
    replicas,
    modelRoutes: identity.modelRoutes.length,
  };
}

if (
  process.argv[1] &&
  pathToFileURL(process.argv[1]).href === import.meta.url
) {
  try {
    console.log(JSON.stringify(checkPiConfig(decode(readFileSync(0, "utf8")))));
  } catch (error) {
    console.error(
      error instanceof TypeError
        ? "Malformed managed deployment configuration"
        : error.message,
    );
    process.exitCode = 1;
  }
}
