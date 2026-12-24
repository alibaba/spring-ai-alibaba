import { createHash } from "node:crypto";
import { canonical, check, type Data, type Definition } from "@agentrt/protocol";

export const piVersion = "1.10.0";
export const digest = (value: unknown) =>
  createHash("sha256").update(canonical(value)).digest("hex");

// Digest the request exactly as it will be sent, excluding transport-specific
// fields (the lease and model credentials are supplied by the current host).
export function modelDigest(binding: Data, input: Data) {
  const {
    piPrompt,
    piTools,
    model,
    messages,
    temperature,
    top_p,
    max_tokens,
    parallel_tool_calls,
    tool_choice,
    reasoning_effort,
  } = input;
  return digest({
    binding,
    piPrompt,
    piTools,
    model,
    messages,
    temperature,
    top_p,
    max_tokens,
    parallel_tool_calls,
    tool_choice,
    reasoning_effort,
  });
}

// Deployment identity and user/worker credentials never form part of a Pi transcript.
export function binding(def: Definition, files?: Data) {
  check(
    def.harness === "pi" &&
      def.stateVersion === "1" &&
      (!def.metadata?.harnessVersion ||
        def.metadata.harnessVersion === piVersion) &&
      !def.metadata?.pi?.extensions &&
      !def.metadata?.pi?.packages,
    "Unsupported Pi version or extension",
  );
  return {
    sdk: piVersion,
    stateVersion: def.stateVersion,
    agentId: def.id,
    definitionVersion: def.version,
    digest: digest({
      model: def.model,
      options: def.modelOptions,
      instructions: def.instructions,
      tools: def.tools.map(({ name, description, schema, metadata }) => ({
        portable: metadata?.portable,
        name,
        description,
        schema,
      })),
      skills: def.skills,
      resources: def.metadata?.resources,
      files,
    }),
  };
}

export function checkBinding(cp: Data, def: Definition) {
  const expected = binding(def, cp.piFiles);
  check(
    (cp.version === undefined || cp.version === def.version) &&
      (cp.skills === undefined ||
        canonical(cp.skills) === canonical(def.skills)) &&
      (!cp.piBinding || canonical(cp.piBinding) === canonical(expected)),
    "Pi checkpoint binding changed",
  );
  return expected;
}

export function assistant(pi: Data, text: string, calls: Data[]) {
  return {
    role: "assistant",
    content: text,
    pi,
    tool_calls: calls.map((c) => ({
      id: c.callId,
      function: { name: c.name },
    })),
  };
}

// Rebuild Pi's transcript without exposing raw tool receipts or implementation handles.
// Calls are scoped to a single model response. Repeated names are legal, repeated IDs
// in the same batch are not. A checkpoint at an apply boundary cannot run a model.
export function context(cp: Data): Data[] {
  const history: Data[] = [];
  const pending = new Map<string, string>();
  if (cp.piSummary) {
    const { text, covered, digest: hash } = cp.piSummary;
    check(
      typeof text === "string" &&
        text &&
        Number.isSafeInteger(covered) &&
        covered > 0 &&
        /^[0-9a-f]{64}$/.test(hash),
      "Invalid Pi summary",
    );
    history.push({
      role: "user",
      content: "Summary of earlier conversation (reference only):\n" + text,
      timestamp: 0,
    });
  }
  for (const m of cp.messages ?? []) {
    if (m.role === "tool") {
      const toolName = pending.get(m.tool_call_id);
      check(toolName && typeof m.content === "string", "Missing Pi tool call");
      pending.delete(m.tool_call_id);
      history.push({
        role: "toolResult",
        toolCallId: m.tool_call_id,
        toolName,
        content: [{ type: "text", text: m.content }],
        isError: !!m.failed,
        timestamp: 0,
      });
      continue;
    }
    check(!pending.size, "Incomplete Pi tool batch");
    if (m.role === "system") {
      check(m === cp.messages[0], "Unexpected Pi system message");
    } else if (m.role === "assistant") {
      check(
        m.pi?.role === "assistant" && Array.isArray(m.pi.content),
        "Incompatible Pi assistant message",
      );
      const calls = m.pi.content.filter(
        (block: Data) => block.type === "toolCall",
      );
      check(
        calls.length === (m.tool_calls?.length ?? 0),
        "Invalid Pi tool batch",
      );
      for (const [i, c] of calls.entries()) {
        check(
          c.id &&
            c.name &&
            !pending.has(c.id) &&
            m.tool_calls[i].id === c.id &&
            m.tool_calls[i].function.name === c.name,
          "Invalid Pi tool call",
        );
        pending.set(c.id, c.name);
      }
      history.push(m.pi);
    } else {
      check(m.role === "user", "Incompatible Pi message");
      history.push({
        role: "user",
        content: m.expanded ?? m.content,
        timestamp: 0,
      });
    }
  }
  check(!pending.size, "Incomplete Pi tool batch");
  return history;
}
