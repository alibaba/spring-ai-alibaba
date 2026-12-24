import { check, integer, id, obj, type Definition } from "@agentrt/protocol";
import { bound } from "./records.js";
import { argumentsFor } from "./arguments.js";

export function validateDefinition(def: Definition) {
  obj(def);
  id(def.id);
  id(def.version);
  id(def.harness);
  id(def.stateVersion);
  if (def.modelExecution !== undefined)
    check(
      ["inline", "worker"].includes(def.modelExecution),
      "invalid model placement",
    );
  if (def.queue !== undefined) id(def.queue, "queue");
  if (def.requiredCapabilities !== undefined) {
    check(
      Array.isArray(def.requiredCapabilities) &&
        def.requiredCapabilities.length <= 64,
      "invalid capabilities",
    );
    def.requiredCapabilities.forEach((name) => id(name, "capability"));
  }
  if (def.modelRoute !== undefined) {
    id(def.modelRoute, "modelRoute");
    check(
      typeof def.model === "string" && !!def.model.trim(),
      "model required for route",
    );
  }
  if (def.modelOptions !== undefined) {
    const opts = obj(def.modelOptions);
    for (const [key, value] of Object.entries(opts)) {
      switch (key) {
        case "temperature":
        case "topP":
          check(
            typeof value === "number" &&
              value >= 0 &&
              value <= (key === "topP" ? 1 : 2),
            "invalid sampling parameter",
          );
          break;
        case "maxTokens":
          integer(value, 1, 100000000);
          break;
        case "parallelToolCalls":
          check(typeof value === "boolean", "invalid parallelToolCalls");
          break;
        case "toolChoice":
          check(
            ["none", "auto", "required"].includes(value),
            "invalid toolChoice",
          );
          break;
        case "reasoning":
          check(
            ["minimal", "low", "medium", "high", "xhigh"].includes(value),
            "invalid reasoning",
          );
          break;
        default:
          check(false, "unsupported model option");
      }
    }
  }
  check(
    typeof def.instructions === "string" && Array.isArray(def.tools),
    "invalid definition",
  );
  if (def.handlers !== undefined)
    for (const [key, spec] of Object.entries(obj(def.handlers))) {
      id(key, "handler");
      check(
        ["queue", "join", "reject"].includes(spec?.concurrency),
        "invalid handler concurrency",
      );
    }
  if (def.skills !== undefined) {
    for (const [key, version] of Object.entries(obj(def.skills))) {
      check(
        key.length > 0 &&
          typeof version === "string" &&
          version.trim().length > 0 &&
          !["latest", "HEAD"].includes(version),
        "Skill requires a pinned revision",
      );
    }
  }
  const seen = new Set<string>();
  for (const tool of def.tools) {
    id(tool.name);
    check(
      tool.target === undefined ||
        (typeof tool.target === "string" &&
          !tool.target.startsWith("personal:")),
      "reserved device route",
    );
    if (tool.completionSubject !== undefined) {
      check(
        tool.route === "connector" || tool.route === "hands",
        "external execution required",
      );
      id(tool.completionSubject, "completionSubject");
    }
    if (tool.idempotent !== undefined)
      check(typeof tool.idempotent === "boolean", "invalid tool idempotency");
    if (tool.maxAttempts !== undefined) {
      check(
        tool.route === "local" && tool.idempotent === true,
        "local idempotent tool required",
      );
      integer(tool.maxAttempts, 1, 20);
    }
    if (tool.allowDetached || tool.persistentDelegate)
      check(tool.route === "delegate", "delegation binding required");
    if (tool.manifest !== undefined)
      check(
        tool.route === "hands" &&
          tool.workspace &&
          /^[0-9a-f]{64}$/.test(tool.manifest),
        "workspace manifest required",
      );
    argumentsFor(obj(tool.schema));
    check(!seen.has(tool.name), "duplicate tool");
    seen.add(tool.name);
    check(
      ["local", "hands", "connector", "callback", "delegate"].includes(
        tool.route,
      ),
      "unknown route",
    );
    if (["hands", "connector"].includes(tool.route)) id(tool.target, "target");
  }
  bound(def.maxSteps, 32, 512);
  bound(def.maxAttempts, 3, 20);
  if (def.prices !== undefined) {
    const prices = obj(def.prices);
    integer(prices.inputMicrosPerMillion, 0, 1000000000);
    integer(prices.outputMicrosPerMillion, 0, 1000000000);
  }
  if (def.maxTokensPerTurn !== undefined)
    integer(def.maxTokensPerTurn, 1, 1000000000);
  if (def.maxLostRuns !== undefined) integer(def.maxLostRuns, 0, 1000);
  bound(def.maxDelegates, 8, 64);
  bound(def.maxConcurrentDelegates, 4, 64);
  if (def.historyTurns !== undefined) integer(def.historyTurns, 0, 512);
  return def;
}
