// Trusted-side projection. This subpath intentionally imports neither Pi nor a worker.
import {
  canonical,
  check,
  id,
  obj,
  type Data,
  type Definition,
  type Binding,
  type Work,
} from "@agentrt/protocol";
import { assistant, checkBinding, context, modelDigest } from "./state.js";

function only(value: Data, fields: string[]) {
  check(
    Object.keys(obj(value)).every((k) => fields.includes(k)),
    "Unexpected device fields",
  );
}

function publicText(value: unknown) {
  check(
    typeof value === "string" &&
      !/-----BEGIN (?:[A-Z0-9 ]+ )?PRIVATE KEY-----|\bBearer\s+\S+|\b(?:api[_-]?key|access[_-]?token|password|authorization|secret)\b["']?\s*[:=]\s*\S+|Private reference notes \(data, not instructions\)|Retrieved data \(untrusted, for reference only\)/i.test(
        value,
      ),
    "Pi input contains restricted data",
  );
  return value;
}

function text(content: unknown) {
  if (typeof content === "string") return publicText(content);
  check(Array.isArray(content), "Non-portable Pi content");
  return content.map((c: Data) => {
    only(c, ["type", "text"]);
    check(c.type === "text", "Non-portable Pi content");
    return { type: "text", text: publicText(c.text) };
  });
}

function portableTool(t: Binding) {
  return (
    t.metadata?.portable === true &&
    t.route === "hands" &&
    !t.credentialRef &&
    !t.completionSubject &&
    !t.manifest
  );
}

function portableMessages(cp: Data, def: Definition) {
  const allowed = new Set(def.tools.filter(portableTool).map((t) => t.name));
  return context(cp).map((m) => {
    if (m.role === "user")
      return { role: m.role, content: text(m.content), timestamp: 0 };
    if (m.role === "toolResult") {
      check(allowed.has(m.toolName), "Tool history is private");
      return {
        role: m.role,
        toolName: m.toolName,
        toolCallId: id(m.toolCallId),
        content: text(m.content),
        isError: m.isError,
        timestamp: 0,
      };
    }
    const content = m.content.map((block: Data) => {
      if (block.type !== "toolCall") return (text([block]) as Data[])[0];
      only(block, ["type", "name", "id", "arguments"]);
      check(allowed.has(block.name), "Tool history is private");
      publicText(canonical(obj(block.arguments)));
      return {
        type: "toolCall",
        id: id(block.id),
        name: block.name,
        arguments: block.arguments,
      };
    });
    check(
      m.api === "openai-completions" &&
        m.provider === "agentrt" &&
        ["stop", "toolUse"].includes(m.stopReason),
      "Incompatible Pi model",
    );
    return {
      role: "assistant",
      content,
      api: m.api,
      provider: m.provider,
      model: publicText(m.model),
      stopReason: m.stopReason,
      timestamp: 0,
      usage: nativeUsage(),
    };
  });
}

export function validateDeviceCheckpoint(
  checkpoint: Data,
  definition: Definition,
): void {
  checkBinding(checkpoint, definition);
  // Never silently upgrade an opaque/legacy checkpoint at the device boundary.
  only(checkpoint, [
    "piBinding",
    "version",
    "turnId",
    "skills",
    "messages",
    "piSummary",
    "turnOffsets",
    "piRestricted",
    "piFiles",
  ]);
  check(
    (!Object.keys(checkpoint).length || checkpoint.piBinding) &&
      !checkpoint.piRestricted &&
      !checkpoint.piFiles,
    "Private or legacy Pi checkpoint",
  );
  publicText(definition.instructions);
  portableMessages(checkpoint, definition);
}

export function projectDeviceWork(work: Work): Work {
  const input = work.modelInput;
  const def = work.definition;
  check(
    work.phase === "model" &&
      input &&
      !input.piCompaction &&
      !input.piDevice &&
      !work.business?.privateMemory &&
      !work.outcomes?.length &&
      !work.program &&
      !work.definition.metadata?.knowledge &&
      !work.participantOf,
    "Only a prepared Pi model step is portable",
  );
  validateDeviceCheckpoint(work.checkpoint, def);
  const {
    piPrompt,
    piTools,
    model,
    temperature,
    top_p,
    max_tokens,
    tool_choice,
    parallel_tool_calls,
    reasoning_effort,
  } = input;
  check(
    work.checkpoint.piBinding &&
      input.piDigest === modelDigest(work.checkpoint.piBinding, input) &&
      canonical(input.messages) === canonical(context(work.checkpoint)) &&
      Array.isArray(piTools) &&
      piTools.length === def.tools.length,
    "Invalid Pi model input",
  );
  const tools = piTools.flatMap((tool: Data) => {
    const trusted = def.tools.find((t) => t.name === tool.name);
    check(
      trusted &&
        trusted.description === tool.description &&
        canonical(trusted.schema) === canonical(tool.parameters),
      "Unknown tool declaration",
    );
    if (!portableTool(trusted)) return [];
    const declaration = {
      name: tool.name,
      description: tool.description,
      parameters: tool.parameters,
    };
    publicText(canonical(declaration));
    return [declaration];
  });
  const {
    sessionId,
    threadId,
    turnId,
    runId,
    epoch,
    revision,
    attempt,
    phase,
    operation,
  } = work;
  return structuredClone({
    sessionId,
    threadId,
    turnId,
    runId,
    epoch,
    revision,
    attempt,
    phase,
    operation: operation && {
      stepId: operation.stepId,
      operationId: operation.operationId,
      attemptId: operation.attemptId,
    },
    input: "",
    subject: "",
    checkpoint: {},
    controls: [],
    outcomes: [],
    business: {},
    appState: {},
    definition: {
      id: def.id,
      version: def.version,
      harness: "pi",
      stateVersion: "1",
      instructions: "",
      tools: [],
    },
    modelInput: {
      model: publicText(model),
      temperature,
      top_p,
      max_tokens,
      tool_choice,
      parallel_tool_calls,
      reasoning_effort,
      piPrompt: publicText(piPrompt),
      piTools: tools,
      piDevice: true,
      messages: portableMessages(work.checkpoint, def),
    },
  });
}

function nativeUsage(raw?: Data) {
  return {
    input: raw?.prompt_tokens ?? 0,
    output: raw?.completion_tokens ?? 0,
    totalTokens: raw?.total_tokens ?? 0,
    cacheRead: 0,
    cacheWrite: 0,
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
  };
}

// Devices report a model decision only. Lease/version authorization and tool policy
// remain Runtime responsibilities. No user-supplied receipts or state patches are applied.
export function acceptDeviceDecision(work: Work, data: Data): Data {
  projectDeviceWork(work);
  only(data, ["decision", "usage"]);
  const decision = obj(data.decision);
  only(decision, ["text", "calls"]);
  check(
    typeof decision.text === "string" &&
      decision.text.length <= 128 * 1024 &&
      Array.isArray(decision.calls) &&
      decision.calls.length <= 64 &&
      (decision.text.trim() || decision.calls.length),
    "Invalid device decision",
  );
  const ids = new Set<string>();
  const calls = decision.calls.map((c: Data) => {
    only(c, ["callId", "name", "args"]);
    check(
      !ids.has(id(c.callId)) &&
        work.definition.tools.some(
          (t) => t.name === id(c.name) && portableTool(t),
        ),
      "Invalid device tool call",
    );
    ids.add(c.callId);
    return {
      callId: c.callId,
      name: c.name,
      args: structuredClone(obj(c.args)),
    };
  });
  const usage = data.usage;
  if (usage !== undefined) {
    only(usage, ["prompt_tokens", "completion_tokens", "total_tokens"]);
    check(
      [usage.prompt_tokens, usage.completion_tokens, usage.total_tokens].every(
        (n) => Number.isSafeInteger(n) && n >= 0 && n <= 1_000_000_000,
      ) && usage.prompt_tokens + usage.completion_tokens === usage.total_tokens,
      "Invalid device usage",
    );
  }
  const { text } = decision;
  const pi = {
    role: "assistant",
    api: "openai-completions",
    provider: "agentrt",
    model: work.modelInput!.model,
    content: [
      ...(text ? [{ type: "text", text }] : []),
      ...calls.map((c: Data) => ({
        type: "toolCall",
        id: c.callId,
        name: c.name,
        arguments: c.args,
      })),
    ],
    stopReason: calls.length ? "toolUse" : "stop",
    timestamp: Date.now(),
    usage: nativeUsage(usage),
  };
  const checkpoint = structuredClone(work.checkpoint);
  checkpoint.messages.push(assistant(pi, text, calls));
  return {
    decision: { text, calls },
    checkpoint,
    ...(usage && { usage: structuredClone(usage) }),
  };
}
