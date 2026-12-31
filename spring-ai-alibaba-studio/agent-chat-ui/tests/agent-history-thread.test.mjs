import assert from "node:assert/strict";
import { execFile, spawnSync } from "node:child_process";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { promisify } from "node:util";
import { build } from "esbuild";

const run = promisify(execFile);
const chromium = process.env.CHROMIUM_BIN ?? "chromium";
const hasChromium = spawnSync(chromium, ["--version"]).status === 0;

for (const scenario of [
  "late success",
  "late failure",
  "cleared selection",
  "returned to A",
  "current failure",
  "first send",
  "first send after selection",
]) {
  test(
    `Agent Studio history request lifecycle: ${scenario}`,
    { skip: !hasChromium && "Chromium is not installed" },
    async () => {
      const dir = await mkdtemp(join(tmpdir(), "agent-history-thread-"));
      try {
        const { outputFiles } = await build({
          stdin: {
            loader: "jsx",
            resolveDir: process.cwd(),
            contents: `
              import React, { act } from "react";
              import { flushSync } from "react-dom";
              import { createRoot } from "react-dom/client";
              import { StreamProvider, useStream } from "./src/providers/Stream";
              globalThis.IS_REACT_ACT_ENVIRONMENT = true;
              const scenario = ${JSON.stringify(scenario)};
              let context;
              let thread = scenario.startsWith("first send") ? null : "A";
              const requests = new Map();
              const errors = [];
              const root = createRoot(document.getElementById("fixture"));
              function Probe() { context = useStream(); return null; }
              const render = () => <StreamProvider><Probe /></StreamProvider>;
              globalThis.agentThread = () => ({
                currentThreadId: thread, appName: "agent", userId: "user",
                mode: "agent", selectedGraph: "",
                isNewlyCreatedThread: id => id === "new",
                createThread: async () => {
                  thread = "new";
                  if (scenario === "first send after selection") {
                    flushSync(() => root.render(render()));
                  } else {
                    root.render(render());
                  }
                  return { thread_id: thread };
                },
              });
              globalThis.sessionHistory = (_, __, id) =>
                new Promise((resolve, reject) => requests.set(id, { resolve, reject }));
              globalThis.historyError = (msg) => errors.push(msg);
              const history = (content) => ({
                values: { messages: [{ messageType: "assistant", content }] }
              });
              const check = (ok, reason) => { if (!ok) throw Error(reason); };
              const contents = () => context.messages.map(m => m.message.content).join(",");
              try {
                await act(async () => root.render(render()));
                if (thread === "A") check(requests.has("A"), "A history was not requested");
                const oldA = requests.get("A");
                if (scenario.startsWith("first send")) {
                  await act(async () => context.sendMessage("hello"));
                  check(contents() === "hello,reply", "first exchange was not displayed");
                  await act(async () => requests.get("new")?.resolve({ values: { messages: [] } }));
                  check(contents() === "hello,reply", "empty history erased the first exchange");
                  await act(async () => { thread = null; root.render(render()); });
                  requests.delete("new");
                  await act(async () => { thread = "new"; root.render(render()); });
                  check(requests.has("new"), "reopening the thread did not load history");
                  await act(async () => requests.get("new").resolve(history("saved")));
                  check(contents() === "saved", "saved history was not displayed on return");
                  document.body.dataset.result = "pass";
                } else if (scenario === "current failure") {
                  await act(async () => oldA.reject(new Error("A failed")));
                  check(contents() === "" && errors.length === 1,
                    "a current history request failure was not reported");
                  document.body.dataset.result = "pass";
                } else {
                  await act(async () => {
                    thread = scenario === "cleared selection" ? null : "B";
                    root.render(render());
                  });
                  if (thread === "B") {
                    check(requests.has("B"), "B history was not requested");
                    await act(async () => requests.get("B").resolve(history("B history")));
                    check(contents() === "B history", "B history was not displayed");
                  }
                  if (scenario === "returned to A") {
                    await act(async () => { thread = "A"; root.render(render()); });
                    check(requests.get("A") !== oldA, "a new A history was not requested");
                    await act(async () => requests.get("A").resolve(history("new A history")));
                    check(contents() === "new A history", "latest A history was not displayed");
                  }
                  await act(async () => {
                    if (scenario === "late failure") oldA.reject(new Error("A failed"));
                    else oldA.resolve(history("old A history"));
                  });
                  const expected = thread === "B" ? "B history" : thread === "A" ? "new A history" : "";
                  check(contents() === expected,
                    "a stale history request replaced the current selection");
                  check(errors.length === 0, "a stale history request displayed an error");
                  document.body.dataset.result = "pass";
                }
              } catch (error) {
                document.body.dataset.result = error.message;
              }
            `,
          },
          bundle: true,
          format: "esm",
          write: false,
          plugins: [
            {
              name: "agent-history-thread-fixtures",
              setup(builder) {
                builder.onResolve(
                  { filter: /^(@\/lib\/spring-ai-api|\.\/Thread|sonner)$/ },
                  ({ path }) => ({ path, namespace: "test-fixture" }),
                );
                builder.onLoad(
                  { filter: /.*/, namespace: "test-fixture" },
                  ({ path }) => ({
                    contents: {
                      "@/lib/spring-ai-api":
                        "export const createApiClient = () => ({ getSession: globalThis.sessionHistory, async *runAgentStream() { yield { chunk: 'reply' }; } });",
                      "./Thread":
                        "export const useThreads = () => globalThis.agentThread();",
                      sonner:
                        "export const toast = { info() {}, error: (...args) => globalThis.historyError(...args) };",
                    }[path],
                  }),
                );
              },
            },
          ],
        });
        await writeFile(
          join(dir, "index.html"),
          `<!doctype html><div id="fixture"></div>
          <script type="module">${outputFiles[0].text.replaceAll("</script", "<\\/script")}</script>`,
        );
        const { stdout } = await run(
          chromium,
          [
            "--headless",
            "--no-sandbox",
            "--disable-gpu",
            "--disable-dev-shm-usage",
            "--no-first-run",
            `--user-data-dir=${join(dir, "profile")}`,
            "--virtual-time-budget=10000",
            "--dump-dom",
            `file://${join(dir, "index.html")}`,
          ],
          { timeout: 25000, maxBuffer: 16 * 1024 * 1024 },
        );
        assert.equal(
          stdout.match(/<body[^>]*data-result="([^"]*)"/)?.[1],
          "pass",
        );
      } finally {
        await rm(dir, { recursive: true, force: true });
      }
    },
  );
}
