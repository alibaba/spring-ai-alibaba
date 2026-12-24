import { normalizeContext } from "@earendil-works/pi-ai";
import {
  createAgentSession,
  VERSION,
  getPackageDir,
  ModelRuntime,
  SettingsManager,
  SessionManager,
  DefaultResourceLoader,
  type ToolDefinition,
} from "@earendil-works/pi-coding-agent";
import { mkdir, mkdtemp, writeFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, dirname, resolve, sep } from "node:path";
import { projectFiles, binding } from "@agentrt/workspace";
import type { ModelOptions } from "@agentrt/ts-worker/adapter";
type AppModel = ModelOptions & {
  workspace?: string;
  allowShell?: boolean;
  maxHistoryBytes?: number;
};
import type { Model } from "@earendil-works/pi-ai";
import { stream } from "@earendil-works/pi-ai/api/openai-completions";
import { identity, type Handler, type Claim } from "@agentrt/adapter-sdk";
import { check, type Data } from "@agentrt/protocol";

import {
  assistant,
  checkBinding,
  context,
  digest,
  modelDigest,
  piVersion,
} from "./state.js";
import { applySummary, compact } from "./compaction.js";

function provider(config: AppModel, input: Data) {
  const model: Model<"openai-completions"> = {
    id: input.model,
    name: input.model,
    api: "openai-completions",
    provider: "agentrt",
    baseUrl: config.baseURL,
    reasoning: !!input.reasoning_effort,
    input: ["text"],
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
    contextWindow: 128000,
    maxTokens: input.max_tokens ?? 8192,
  };

  return model;
}

// Resolve native Pi resources, prompt templates and skill commands before Runtime
// commits the input. No tool implementation or model credential survives this step.
async function prepareNative(config: AppModel, work: Claim, input: Data) {
  const cp = work.checkpoint;
  const model = provider(config, input);
  const dir = await mkdtemp(join(tmpdir(), "agentrt-pi-"));
  try {
    const cwd = join(dir, "project"),
      agentDir = join(dir, "agent");
    await mkdir(cwd);
    await mkdir(agentDir);
    for (const [path, data] of Object.entries(cp.piFiles ?? {})) {
      const file = resolve(cwd, path);
      check(
        file.startsWith(cwd + sep) &&
          typeof data === "string" &&
          /^(?:AGENTS\.md|\.pi\/prompts\/[^/\\]+\.md|\.(?:pi|agents)\/skills\/(?:[^/\\]+\.md|[^/\\]+\/SKILL\.md))$/.test(
            path,
          ) &&
          !path
            .split("/")
            .some((segment) => segment === ".." || segment === "."),
        "Invalid Pi resource",
      );
      await mkdir(dirname(file), { recursive: true });
      await writeFile(file, String(data), { flag: "wx" });
    }
    const settingsManager = SettingsManager.inMemory({
      compaction: { enabled: false },
      retry: { enabled: false },
    });
    const instructions = work.definition.instructions;
    const loader = new DefaultResourceLoader({
      cwd,
      agentDir,
      settingsManager,
      noExtensions: true,
      noSkills: true,
      noPromptTemplates: true,
      additionalSkillPaths: Object.keys(cp.piFiles ?? {})
        .filter((p) => p.includes("/skills/"))
        .map((p) => join(cwd, p)),
      additionalPromptTemplatePaths: Object.keys(cp.piFiles ?? {})
        .filter((p) => p.startsWith(".pi/prompts/"))
        .map((p) => join(cwd, p)),
      noThemes: true,
      noContextFiles: true,
      agentsFilesOverride: () => ({
        agentsFiles: cp.piFiles?.["AGENTS.md"]
          ? [{ path: "AGENTS.md", content: cp.piFiles["AGENTS.md"] }]
          : [],
      }),
      appendSystemPrompt: [
        instructions,
        "Project paths in the tools must be relative to the workspace.",
      ],
    });
    await loader.reload();
    const modelRuntime = await ModelRuntime.create({
      authPath: join(agentDir, "auth.json"),
      modelsPath: null,
      modelsStorePath: join(agentDir, "models"),
      refreshOnCreate: false,
    });
    modelRuntime.registerProvider("agentrt", {
      baseUrl: config.baseURL,
      api: "openai-completions",
      apiKey: "handled-by-adapter",
      models: [model],
    });
    const sessionManager = SessionManager.inMemory(cwd);
    const tools = work.definition.tools.map((t) => t.name);
    // The SDK supplies its native tool guidance. Implementations are never
    // reachable from its model loop, including for custom Managed tools.
    const customTools: ToolDefinition[] = work.definition.tools
      .filter((t) => !t.metadata?.workspace)
      .map((t) => ({
        name: t.name,
        label: t.name,
        description: t.description,
        parameters: t.schema as ToolDefinition["parameters"],
        execute: async () => {
          throw Error("Runtime must dispatch this call");
        },
      }));
    const { session } = await createAgentSession({
      cwd,
      agentDir,
      settingsManager,
      resourceLoader: loader,
      sessionManager,
      modelRuntime,
      model,
      tools,
      customTools,
    });
    try {
      const normalize = (s: string) =>
        s.replaceAll(cwd, ".").replaceAll(getPackageDir(), "pi");
      const last = cp.messages.at(-1);
      if (
        last?.role === "user" &&
        !last.expanded &&
        last.content.startsWith("/")
      ) {
        await session.steer(last.content);
        const expanded = session.getSteeringMessages()[0];
        check(typeof expanded === "string", "Pi prompt expansion failed");
        last.expanded = normalize(expanded);
      }
      input.piPrompt = normalize(session.systemPrompt);
      input.piTools = session.agent.state.tools.map(
        ({ name, description, parameters }) => ({
          name,
          description,
          parameters,
        }),
      );
      check(
        input.piTools.length === tools.length &&
          input.piTools.every((t: Data) => tools.includes(t.name)),
        "Unexpected Pi tool selection",
      );
      input.messages = context(cp);
      input.piDigest = modelDigest(cp.piBinding, input);
      delete input.tools;
      delete input.project;
    } finally {
      session.dispose();
    }
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
}

export function inspectPi() {
  check(VERSION === piVersion, "Unverified Pi SDK version");
  return { sdk: VERSION, stateVersion: "1", api: "openai-completions" };
}
export function piAdapter(config: AppModel, shared: Handler): Handler {
  inspectPi();
  return async (work, signal, preview) => {
    signal.throwIfAborted();
    const cp = work.checkpoint;
    const input = work.modelInput;
    const def = work.definition;
    const device = work.phase === "model" && input?.piDevice === true;
    if (!device) {
      if (!cp.piBinding && cp.messages?.length) cp.piRestricted = true;
      cp.piBinding = checkBinding(cp, def);
    }
    if (work.phase === "ready") {
      if (
        config.workspace &&
        !cp.piFiles &&
        def.tools.some(
          (t) =>
            t.route === "local" &&
            t.metadata?.workspace === binding(config.workspace!),
        )
      ) {
        cp.piFiles = await projectFiles(config.workspace);
        delete cp.piBinding;
        cp.piBinding = checkBinding(cp, def);
      }
      if (cp.modelResult) {
        check(
          cp.piSummary?.text === cp.modelResult.text &&
            !cp.modelResult.calls?.length,
          "Invalid Pi summary result",
        );
        delete cp.modelResult;
      } else {
        const summary = compact(
          work,
          config.model,
          config.maxHistoryBytes ?? 256 * 1024,
        );
        if (summary) return summary;
      }
      if (
        work.business.privateMemory ||
        work.documents?.length ||
        cp.signal ||
        cp.retrieval
      )
        cp.piRestricted = true;
      const change = await shared(work, signal, preview);
      await prepareNative(config, work, change.modelInput);
      signal.throwIfAborted();
      return change;
    }
    if (work.phase === "apply") {
      const calls: Data[] = cp.messages.at(-1)?.tool_calls;
      const results = new Map(work.outcomes.map((o) => [o.callId, o]));
      check(
        calls?.length &&
          results.size === calls.length &&
          results.size === work.outcomes.length &&
          new Set(work.outcomes.map((o) => o.resultId)).size === calls.length,
        "Invalid Pi results",
      );
      const outcomes = calls.map((c) => {
        const receipt = results.get(c.id);
        check(
          receipt && receipt.name === c.function.name,
          "Missing Pi receipt",
        );
        results.delete(c.id);
        return receipt;
      });
      const change = await shared({ ...work, outcomes }, signal, preview);
      const messages = cp.messages.slice(-outcomes.length);
      outcomes.forEach((outcome, i) => {
        if (!def.tools.find((t) => t.name === outcome.name)?.metadata?.portable)
          cp.piRestricted = true;
        messages[i].failed = outcome.failed;
      });
      context(cp);
      return change;
    }
    if (work.phase !== "model") return shared(work, signal, preview);
    check(input, "Missing Pi model input");
    if (!device) {
      // Older stateVersion=1 prepares persisted the project instead of the rendered
      // transcript. Rebuild those only on a trusted host, using the frozen files.
      if (!input.piDigest && !input.piCompaction)
        await prepareNative(config, work, input);
      check(
        input.piDigest ===
          (input.piCompaction
            ? digest(cp.piBinding)
            : modelDigest(cp.piBinding, input)),
        "Pi model binding changed",
      );
    }
    const stop = AbortSignal.any([
      signal,
      AbortSignal.timeout(config.timeoutMs ?? 300000),
    ]);
    stop.throwIfAborted();
    // Exactly one native model stream. Runtime owns budgets, retries and dispatch.
    let status = 0;
    const events = stream(
      provider(config, input),
      normalizeContext({
        systemPrompt: input.piPrompt,
        messages: input.messages,
        tools: input.piTools,
      }),
      {
        signal: stop,
        apiKey: config.apiKey,
        maxRetries: 0,
        onResponse: (response) => {
          status = response.status;
        },
        maxTokens: input.max_tokens,
        temperature: input.temperature,
        toolChoice: input.tool_choice,
        reasoningEffort: input.reasoning_effort,
        onPayload: (body: unknown) => ({
          ...(body as Data),
          top_p: input.top_p,
          parallel_tool_calls: input.parallel_tool_calls,
          ...(config.proxy ? { agentrtLease: identity(work) } : {}),
        }),
      },
    );
    for await (const event of events) {
      if (event.type === "text_delta" && !input.piCompaction)
        await preview(event.delta).catch(() => {});
    }
    stop.throwIfAborted();
    const msg = await events.result();
    // Replaying an invalid request cannot repair it. Never copy provider
    // diagnostics into a public Turn; they may include request contents.
    if (status >= 400 && status < 500 && ![408, 409, 425, 429].includes(status))
      return {
        kind: "fail",
        retry: false,
        reason: "Model request rejected (HTTP " + status + ")",
      };
    check(
      ["stop", "toolUse"].includes(msg.stopReason),
      "Pi returned incomplete output",
    );
    const calls = msg.content
      .filter((c) => c.type === "toolCall")
      .map((c) => {
        check(!c.argumentsError, "Invalid Pi tool arguments");
        return { callId: c.id, name: c.name, args: c.arguments };
      });
    const text = msg.content
      .filter((c) => c.type === "text")
      .map((c) => c.text)
      .join("");
    const result = {
      kind: "decision",
      decision: { text, calls },
      usage: {
        prompt_tokens:
          msg.usage.input + msg.usage.cacheRead + msg.usage.cacheWrite,
        completion_tokens: msg.usage.output,
        total_tokens: msg.usage.totalTokens,
      },
    };
    if (device) return result;
    if (input.piCompaction) {
      check(!calls.length, "Pi compaction cannot invoke tools");
      applySummary(cp, input.piCompaction, text);
    } else {
      cp.messages.push(assistant(msg, text, calls));
    }
    return { ...result, checkpoint: cp, rawResponse: msg };
  };
}
