import { createInitialSystemMessage } from "@earendil-works/pi-ai";
import {
  createAgentSession,
  ModelRuntime,
  SettingsManager,
  SessionManager,
  DefaultResourceLoader,
  type ToolDefinition,
} from "@earendil-works/pi-coding-agent";
import { mkdir, mkdtemp, writeFile, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, dirname, resolve, sep } from "node:path";
import { projectFiles, binding } from "@saa/workspace";
import type { ModelOptions } from "@saa/ts-worker/adapter";
type AppModel = ModelOptions & { workspace?: string; allowShell?: boolean };
import type { Message, Model, AssistantMessage } from "@earendil-works/pi-ai";
import { stream } from "@earendil-works/pi-ai/api/openai-completions";
import { identity, type Handler } from "@saa/adapter-sdk";
import { check, type Data } from "@saa/protocol";

// Freeze native Pi messages, including tool ids, before starting the model.
// Keep Pi's own assistant payload (thinking blocks, signatures) across takeovers.
function context(messages: Data[]) {
  const names = new Map<string, string>();
  const history: Message[] = [];
  for (const m of messages) {
    const timestamp = Date.now();
    if (m.role === "system") {
      history.push({ role: "system", content: m.content, timestamp });
      continue;
    }
    if (m.role === "assistant") {
      for (const c of m.tool_calls ?? []) names.set(c.id, c.function.name);
      history.push(m.pi);
    } else if (m.role === "tool") {
      const toolName = names.get(m.tool_call_id);
      check(toolName, "Missing Pi tool call");
      history.push({
        role: "toolResult",
        toolCallId: m.tool_call_id,
        toolName,
        content: [{ type: "text", text: m.content }],
        isError: !!m.failed,
        timestamp,
      });
    } else
      history.push({
        role: "user",
        content: m.expanded ?? m.content,
        timestamp,
      });
  }
  return history;
}

export function piAdapter(config: AppModel, shared: Handler): Handler {
  return async (work, signal, preview) => {
    if (work.phase === "ready") {
      const change = await shared(work, signal, preview);
      if (
        config.workspace &&
        !change.checkpoint.piFiles &&
        work.definition.tools.some(
          (t) =>
            t.route === "local" &&
            t.metadata?.workspace === binding(config.workspace!),
        )
      )
        change.checkpoint.piFiles = await projectFiles(config.workspace);
      change.modelInput.project = change.checkpoint.piFiles;
      change.modelInput.messages = context(change.modelInput.messages);
      return change;
    }
    if (work.phase === "apply") {
      const change = await shared(work, signal, preview);
      const messages = change.checkpoint.messages.slice(-work.outcomes.length);
      work.outcomes.forEach((outcome, i) => {
        messages[i].failed = outcome.failed;
      });
      return change;
    }
    if (work.phase !== "model") return shared(work, signal, preview);
    const input = work.modelInput!;
    const model: Model<"openai-completions"> = {
      id: input.model,
      name: input.model,
      api: "openai-completions",
      provider: "saa",
      baseUrl: config.baseURL,
      reasoning: !!input.reasoning_effort,
      input: ["text"],
      cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0 },
      contextWindow: 128000,
      maxTokens: input.max_tokens ?? 8192,
    };
    const dir = await mkdtemp(join(tmpdir(), "saa-pi-"));
    try {
      const cwd = join(dir, "project"),
        agentDir = join(dir, "agent");
      await mkdir(cwd);
      await mkdir(agentDir);
      for (const [path, data] of Object.entries(input.project ?? {})) {
        const file = resolve(cwd, path);
        check(
          file.startsWith(cwd + sep) && file.endsWith(".md"),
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
        noThemes: true,
        noContextFiles: true,
        agentsFilesOverride: () => ({
          agentsFiles: input.project?.["AGENTS.md"]
            ? [{ path: "AGENTS.md", content: input.project["AGENTS.md"] }]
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
      modelRuntime.registerProvider("saa", {
        baseUrl: config.baseURL,
        api: "openai-completions",
        apiKey: "handled-by-adapter",
        models: [model],
      });
      const sessionManager = SessionManager.inMemory(cwd);
      const messages: Message[] = input.messages;
      const last = messages.at(-1);
      const isPrompt =
        last?.role === "user" && typeof last.content === "string";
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
      const agent = session.agent;
      const stop = AbortSignal.any([
        signal,
        AbortSignal.timeout(config.timeoutMs ?? 300000),
      ]);
      const abort = () => agent.abort();
      stop.addEventListener("abort", abort, { once: true });
      try {
        const history = messages
          .slice(0, isPrompt ? -1 : undefined)
          .filter((m) => m.role !== "system");
        sessionManager.appendMessage(
          createInitialSystemMessage(
            session.systemPrompt,
            agent.state.tools.map((t) => ({
              name: t.name,
              description: t.description,
              parameters: t.parameters,
            })),
          )!,
        );
        for (const m of history) sessionManager.appendMessage(m);
        agent.state.messages = sessionManager.buildSessionProjection().messages;
        agent.beforeToolCall = async () => ({
          block: true,
          reason: "Defer to Durable Runtime",
        });
        agent.finishTurn = async () => ({ action: "end" });
        session.subscribe(async (event) => {
          if (
            event.type === "message_update" &&
            event.assistantMessageEvent.type === "text_delta"
          )
            await preview(event.assistantMessageEvent.delta).catch(() => {});
        });
        const priorCount = agent.state.messages.length;
        let dispatched = false;
        agent.streamFunction = (_, ctx, opts) => {
          check(!dispatched, "Pi attempted another inference before commit");
          dispatched = true;
          return stream(model, ctx, {
            ...opts,
            apiKey: config.apiKey,
            maxTokens: input.max_tokens,
            temperature: input.temperature,
            toolChoice: input.tool_choice,
            reasoningEffort: input.reasoning_effort,
            onPayload: (body: unknown) => ({
              ...(body as Data),
              // The SDK discovers resources in an attempt-private directory.
              // Publish stable workspace-relative references to the model.
              messages: (body as Data).messages.map((m: Data) =>
                m.role === "system"
                  ? { ...m, content: m.content.replaceAll(cwd, ".") }
                  : m,
              ),
              top_p: input.top_p,
              parallel_tool_calls: input.parallel_tool_calls,
              ...(config.proxy ? { saaLease: identity(work) } : {}),
            }),
          });
        };
        stop.throwIfAborted();
        if (isPrompt) await session.prompt(last.content as string);
        else await agent.continue();
        stop.throwIfAborted();
        const results = agent.state.messages.slice(priorCount);
        const msg = results.findLast(
          (m): m is AssistantMessage => m.role === "assistant",
        );
        if (isPrompt) {
          const user = results.findLast((m) => m.role === "user");
          if (user?.role === "user")
            work.checkpoint.messages.at(-1).expanded = user.content;
        }
        check(
          msg && ["stop", "toolUse"].includes(msg.stopReason),
          "Pi returned incomplete output",
        );
        const calls = msg.content
          .filter((c) => c.type === "toolCall")
          .map((c) => ({ callId: c.id, name: c.name, args: c.arguments }));
        const text = msg.content
          .filter((c) => c.type === "text")
          .map((c) => c.text)
          .join("");
        work.checkpoint.messages.push({
          role: "assistant",
          content: text,
          pi: msg,
          tool_calls: calls.map((c) => ({
            id: c.callId,
            function: { name: c.name },
          })),
        });
        return {
          kind: "decision",
          decision: { text, calls },
          checkpoint: work.checkpoint,
          rawResponse: msg,
          usage: {
            prompt_tokens: msg.usage.input,
            completion_tokens: msg.usage.output,
            total_tokens: msg.usage.totalTokens,
          },
        };
      } finally {
        stop.removeEventListener("abort", abort);
        session.dispose();
      }
    } finally {
      await rm(dir, { recursive: true, force: true });
    }
  };
}
