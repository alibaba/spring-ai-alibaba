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

for (const action of ["send", "resume", "send with a new run"]) {
  test(
    `Agent Studio isolates streams across thread switches: ${action}`,
    { skip: !hasChromium && "Chromium is not installed" },
    async () => {
      const dir = await mkdtemp(join(tmpdir(), "agent-stream-thread-"));
      try {
        const { outputFiles } = await build({
          stdin: {
            loader: "jsx",
            resolveDir: process.cwd(),
            contents: `
              import React, { act } from "react";
              import { createRoot } from "react-dom/client";
              import { ThreadProvider, useThreads } from "./src/providers/Thread";
              import { StreamProvider, useStream } from "./src/providers/Stream";
              globalThis.IS_REACT_ACT_ENVIRONMENT = true;
              const runs = new Map();
              const event = chunk => new TextEncoder().encode(
                "data: " + JSON.stringify({ chunk }) + "\\n\\n");
              globalThis.fetch = async (url, options) => {
                if (url.endsWith("/threads")) return { ok: true, json: async () => [] };
                if (url.includes("/threads/")) {
                  const content = url.split("/").pop() + " history";
                  const messages = [{ messageType: "assistant", content }];
                  return { ok: true, json: async () => ({ values: { messages } }) };
                }
                const { threadId } = JSON.parse(options.body);
                return new Response(new ReadableStream({
                  start(controller) {
                    // Let an already queued chunk through even after cancellation.
                    runs.set(threadId, { controller, signal: options.signal });
                    controller.enqueue(event(threadId + "1"));
                  },
                }));
              };
              let stream, select;
              function Probe() {
                stream = useStream();
                select = useThreads().setCurrentThreadId;
                return null;
              }
              const root = createRoot(document.getElementById("fixture"));
              const check = (ok, reason) => { if (!ok) throw Error(reason); };
              const contents = () => stream.messages.map(m => m.message.content).join(",");
              const finish = (id) => {
                const { controller } = runs.get(id);
                controller.enqueue(event(id + "2"));
                controller.close();
              };
              try {
                await act(async () => root.render(
                  <ThreadProvider initialLock={{ mode: "agent", agent: "agent" }}>
                    <StreamProvider><Probe /></StreamProvider>
                  </ThreadProvider>
                ));
                await act(async () => select("A"));
                let a, b;
                await act(async () => {
                  a = ${action === "resume" ? "stream.resumeFeedback([])" : 'stream.sendMessage("start")'};
                });
                check(contents().endsWith(",A1"), "A did not receive its first chunk");
                await act(async () => select("B"));
                check(contents() === "B history", "B history was not loaded: " + contents());
                const overlap = ${action === "send with a new run"};
                if (overlap) {
                  check(!stream.isStreaming, "A still blocks sending in B");
                  await act(async () => { b = stream.sendMessage("next"); });
                }
                await act(async () => {
                  finish("A");
                  await a.catch(error => { if (error.name !== "AbortError") throw error; });
                });
                const expected = overlap ? "B history,next,B1" : "B history";
                check(contents() === expected, "A's late chunk changed B: " + contents());
                check(runs.get("A").signal.aborted, "A remained active after switching");
                if (overlap) {
                  check(stream.isStreaming && !runs.get("B").signal.aborted, "A's cleanup stopped B");
                  await act(async () => { finish("B"); await b; });
                  check(!stream.isStreaming && contents() === "B history,next,B1B2", "B did not finish");
                }
                document.body.dataset.result = "pass";
              } catch (error) {
                document.body.dataset.result = error.message;
              }
            `,
          },
          define: {
            "process.env.NEXT_PUBLIC_API_URL": '""',
            "process.env.NEXT_PUBLIC_USER_ID": '"user"',
          },
          bundle: true,
          format: "esm",
          write: false,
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
