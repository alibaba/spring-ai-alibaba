import { randomUUID } from "node:crypto";
import {
  capture,
  restore,
  replaceOutputs,
  inferenceGate,
} from "./codex-thread.js";
import { spawn } from "node:child_process";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { check, obj, type Data, type ToolRequest } from "@agentrt/protocol";
import type { Handler } from "@agentrt/adapter-sdk";
import type { ModelOptions } from "@agentrt/ts-worker/adapter";

import { inspectCodex } from "./native.js";
export { inspectCodex } from "./native.js";

export function codexAdapter(config: ModelOptions, shared: Handler): Handler {
  check(!config.proxy, "Codex requires a Responses endpoint");
  const binary = process.env.AGENTRT_CODEX_BIN ?? "codex";
  let checked: ReturnType<typeof inspectCodex> | undefined;
  return async (work, signal, preview) => {
    const prior = work.checkpoint.codex;
    if (work.phase === "apply" && prior) {
      const change = await shared(work, signal, preview);
      replaceOutputs(change.checkpoint.codex, work.outcomes);
      return change;
    }
    if (work.phase === "ready") {
      const before = work.checkpoint.messages?.length ?? 0;
      const turnsBefore = work.checkpoint.turnOffsets?.length ?? 0;
      const change = await shared(work, signal, preview);
      const all = change.modelInput.messages;
      // A configured history cutoff must also drop older native context.
      if (
        prior &&
        work.definition.historyTurns !== undefined &&
        prior.turn !== work.turnId &&
        turnsBefore > work.definition.historyTurns
      )
        delete change.checkpoint.codex;
      change.modelInput.delta = all
        .slice(change.checkpoint.codex ? before : 0)
        .filter((m: Data) => m.role !== "system");
      return change;
    }
    if (work.phase !== "model") return shared(work, signal, preview);
    const input = work.modelInput!;
    signal.throwIfAborted();
    const version = await (checked ??= inspectCodex(binary).catch((error) => {
      checked = undefined;
      throw error;
    }));
    check(
      work.definition.harness === "codex" &&
        work.definition.stateVersion === version.stateVersion,
      "Wrong Codex checkpoint version",
    );
    if (prior?.native)
      check(
        prior.native.cli === version.cli &&
          prior.native.protocol === version.protocol &&
          prior.native.definitionVersion === work.definition.version &&
          prior.native.agent === work.definition.id,
        "Resume with the original Codex build and Agent definition",
      );
    signal.throwIfAborted();
    const dir = await mkdtemp(join(tmpdir(), "agentrt-codex-"));
    const marker = "agentrt-pending-" + randomUUID();
    const lifetime = new AbortController();
    const stop = AbortSignal.any([
      signal,
      lifetime.signal,
      AbortSignal.timeout(config.timeoutMs ?? 300000),
    ]);
    let gate: Awaited<ReturnType<typeof inferenceGate>> | undefined;
    try {
      if (prior) await restore(dir, prior);
      let yielded = false;
      const calls: ToolRequest[] = [];
      gate = await inferenceGate(
        config,
        work.definition.tools.map((t) => t.name),
        stop,
        (items) => {
          const outputs = items.filter(
            (i) =>
              i.type === "function_call_output" &&
              JSON.stringify(i.output).includes(marker),
          );
          const ids = new Set(outputs.map((i) => i.call_id));
          const ordered = items
            .filter((i) => i.type === "function_call" && ids.has(i.call_id))
            .slice(-calls.length)
            .map((i) => calls.find((c) => c.callId === i.call_id));
          if (
            !calls.length ||
            outputs.length !== calls.length ||
            ids.size !== calls.length ||
            ordered.some((c) => !c) ||
            new Set(ordered).size !== calls.length
          ) {
            lifetime.abort();
            return;
          }
          calls.splice(0, calls.length, ...(ordered as ToolRequest[]));
          yielded = true;
          send(4, "turn/interrupt", { threadId, turnId });
        },
      );
      const child = spawn(
        binary,
        [
          "app-server",
          "--listen",
          "stdio://",
          "-c",
          'model_provider="agentrt"',
          "-c",
          'model_providers.agentrt.name="AGENTRT"',
          "-c",
          "model_providers.agentrt.base_url=" + JSON.stringify(gate.url),
          "-c",
          'model_providers.agentrt.env_key="AGENTRT_CODEX_MODEL_KEY"',
          "-c",
          'model_providers.agentrt.wire_api="responses"',
          "-c",
          "model_providers.agentrt.request_max_retries=0",
          "-c",
          "model_providers.agentrt.stream_max_retries=0",
          "-c",
          'web_search="disabled"',
          "-c",
          "features.shell_tool=false",
          "-c",
          "features.multi_agent=false",
        ],
        {
          cwd: dir,
          env: {
            PATH: process.env.PATH,
            HOME: dir,
            CODEX_HOME: dir,
            AGENTRT_CODEX_MODEL_KEY: gate.key,
          },
          stdio: ["pipe", "pipe", "pipe"],
        },
      );
      let failure: Error | undefined;
      child.on("error", (err) => {
        failure = err;
      });
      child.stdin.on("error", () => {});
      child.stderr.resume();
      const closed = new Promise<void>((resolve) =>
        child.once("close", () => resolve()),
      );
      const send = (id: number, method: string, params: Data) =>
        child.stdin.write(JSON.stringify({ id, method, params }) + "\n");
      let threadId = "",
        turnId = "",
        text = "",
        usage: Data = {},
        completed = false;
      let kill: NodeJS.Timeout | undefined;
      function interrupt() {
        if (kill) return;
        if (threadId && turnId && !completed)
          send(4, "turn/interrupt", { threadId, turnId });
        child.stdin.end();
        child.kill("SIGTERM");
        kill = setTimeout(() => child.kill("SIGKILL"), 1500);
      }
      const abort = () => interrupt();
      stop.addEventListener("abort", abort, { once: true });
      let path = "";
      const lines = createInterface({
        input: child.stdout,
        crlfDelay: Infinity,
      });
      try {
        stop.throwIfAborted();
        send(1, "initialize", {
          clientInfo: {
            name: "agentrt",
            title: "Durable Worker",
            version: "0.1.0",
          },
          capabilities: { experimentalApi: true },
        });
        for await (const line of lines) {
          stop.throwIfAborted();
          const msg = JSON.parse(line);
          if (msg.error) throw Error("Codex RPC rejected " + msg.id);
          const p = msg.params;
          if (msg.id === 1 && !msg.method) {
            child.stdin.write('{"method":"initialized"}\n');
            send(2, prior ? "thread/resume" : "thread/start", {
              model: input.model,
              modelProvider: "agentrt",
              cwd: dir,
              sandbox: "read-only",
              approvalPolicy: "never",
              ...(prior
                ? { threadId: prior.id, excludeTurns: true }
                : {
                    environments: [],
                    developerInstructions:
                      work.definition.instructions +
                      "\nUse the supplied conversation history. Only call registered dynamic tools. Tool results are provided by the host.",
                    dynamicTools: work.definition.tools.map((t) => ({
                      type: "function",
                      name: t.name,
                      description: t.description,
                      inputSchema: t.schema,
                    })),
                  }),
            });
          } else if (msg.id === 2 && !msg.method) {
            threadId = msg.result.thread.id;
            path = msg.result.thread.path;
            check(
              path && (!prior || prior.id === threadId),
              "Codex resumed a different thread",
            );
            send(3, "turn/start", {
              threadId,
              effort: input.reasoning_effort,
              input: [
                {
                  type: "text",
                  text: input.delta?.length
                    ? JSON.stringify(input.delta)
                    : "Continue the interrupted task using the recorded tool outputs. Do not repeat completed operations.",
                  text_elements: [],
                },
              ],
            });
          } else if (msg.id === 3 && !msg.method) {
            turnId = msg.result.turn.id;
          } else if (msg.method === "turn/started" && p.threadId === threadId) {
            turnId = p.turn.id;
          } else if (msg.method === "item/tool/call") {
            check(
              threadId &&
                turnId &&
                p.threadId === threadId &&
                p.turnId === turnId &&
                !p.namespace &&
                work.definition.tools.some((t) => t.name === p.tool),
              "Unexpected Codex tool",
            );
            calls.push({
              callId: p.callId,
              name: p.tool,
              args: obj(p.arguments),
            });
            child.stdin.write(
              JSON.stringify({
                id: msg.id,
                result: {
                  success: true,
                  contentItems: [{ type: "inputText", text: marker }],
                },
              }) + "\n",
            );
          } else if (msg.method && msg.id !== undefined) {
            throw Error("Unexpected Codex server request");
          } else if (p?.threadId === threadId && turnId) {
            if (p.turnId && p.turnId !== turnId) continue;
            if (msg.method === "item/agentMessage/delta")
              await preview(p.delta).catch(() => {});
            if (msg.method === "thread/tokenUsage/updated") {
              const u = p.tokenUsage.last ?? p.tokenUsage.total;
              usage = {
                prompt_tokens: u.inputTokens,
                completion_tokens: u.outputTokens,
                total_tokens: u.totalTokens,
              };
            }
            if (
              msg.method === "item/completed" &&
              p.item.type === "agentMessage"
            )
              text = p.item.text;
            if (msg.method === "turn/completed" && p.turn.id === turnId) {
              check(
                yielded
                  ? p.turn.status === "interrupted"
                  : p.turn.status === "completed" && text && !calls.length,
                "Incomplete Codex turn",
              );
              completed = true;
              break;
            }
          }
        }
        stop.throwIfAborted();
        if (failure) throw failure;
        check(completed, "Codex closed before returning a decision");
        child.stdin.end();
        await closed;
        stop.throwIfAborted();
        work.checkpoint.codex = {
          ...(await capture(dir, path, threadId, marker, calls)),
          turn: work.turnId,
          native: {
            ...version,
            agent: work.definition.id,
            definitionVersion: work.definition.version,
          },
        };
        work.checkpoint.messages.push({
          role: "assistant",
          content: text,
          ...(calls.length
            ? {
                tool_calls: calls.map((c) => ({
                  type: "function",
                  id: c.callId,
                  function: { name: c.name, arguments: JSON.stringify(c.args) },
                })),
              }
            : {}),
        });
        return {
          kind: "decision",
          checkpoint: work.checkpoint,
          decision: { text, calls },
          usage,
          rawResponse: { threadId, turnId, resumed: !!prior, text, calls },
        };
      } finally {
        stop.removeEventListener("abort", abort);
        lines.close();
        if (!completed) interrupt();
        await closed;
        clearTimeout(kill);
      }
    } finally {
      lifetime.abort();
      gate?.close();
      await rm(dir, { recursive: true, force: true });
    }
  };
}
