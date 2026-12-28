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

test(
  "Graph Studio only displays run output for the selected thread",
  {
    skip: !hasChromium && "Chromium is not installed",
  },
  async () => {
    const dir = await mkdtemp(join(tmpdir(), "graph-stream-thread-"));
    try {
      const { outputFiles } = await build({
        stdin: {
          loader: "jsx",
          resolveDir: process.cwd(),
          contents: `
          import React, { act } from "react";
          import { createRoot } from "react-dom/client";
          import { GraphStreamProvider, useGraphStream } from "./src/providers/GraphStream";
          globalThis.IS_REACT_ACT_ENVIRONMENT = true;
          let context;
          let thread = "A";
          let emit;
          const render = () => (
            <GraphStreamProvider><Probe /></GraphStreamProvider>
          );
          const root = createRoot(document.getElementById("fixture"));
          function Probe() { context = useGraphStream(); return null; }
          globalThis.graphThread = () => ({ graphName: "graph", userId: "user", currentThreadId: thread });
          globalThis.graphEvents = async function* () {
            for (let i = 0; i < 2; i++) {
              yield await new Promise(resolve => { emit = resolve; });
            }
          };
          let pending;
          const check = (ok, reason) => { if (!ok) throw Error(reason); };
          try {
            await act(async () => root.render(render()));
            await act(async () => { pending = context.sendMessage("run A"); });
            await act(async () => {
              emit({ node: "first", chunk: "A1", state: { value: "A1" } });
            });
            await act(async () => context.setSelectedNodeIndex(0));
            check(context.nodeOutputs.length === 1 && context.currentState.value === "A1",
              "the selected thread did not display its own output");
            await act(async () => { thread = "B"; root.render(render()); });
            const empty = () => context.nodeOutputs.length === 0 && context.currentState === null
              && context.accumulatedChunk === "" && context.selectedNodeIndex === null;
            check(empty(), "switching to B displayed A's timeline, state, text or selection");
            await act(async () => {
              emit({ node: "last", chunk: "A2", state: { value: "A2" } });
              await pending;
            });
            check(empty(), "a late event from A appeared under B");
            await act(async () => { thread = "A"; root.render(render()); });
            check(context.nodeOutputs.length === 2 && context.currentState.value === "A2"
              && context.accumulatedChunk === "A1A2" && context.selectedNodeIndex === 0,
              "returning to A did not restore its most recent run");
            document.body.dataset.result = "pass";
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
            name: "graph-stream-thread-fixtures",
            setup(builder) {
              builder.onResolve(
                { filter: /^(@\/lib\/spring-ai-api|\.\/GraphThread|sonner)$/ },
                ({ path }) => ({ path, namespace: "test-fixture" }),
              );
              builder.onLoad(
                { filter: /.*/, namespace: "test-fixture" },
                ({ path }) => ({
                  contents: {
                    "@/lib/spring-ai-api":
                      "export const createApiClient = () => ({ runGraphStream: globalThis.graphEvents });",
                    "./GraphThread":
                      "export const useGraphThreads = () => globalThis.graphThread();",
                    sonner: "export const toast = { error() {} };",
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
