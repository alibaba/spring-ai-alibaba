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
  "Agent Studio opens the thread selected in the initial URL",
  { skip: !hasChromium && "Chromium is not installed" },
  async () => {
    const dir = await mkdtemp(join(tmpdir(), "agent-thread-url-"));
    try {
      const { outputFiles } = await build({
        stdin: {
          loader: "jsx",
          resolveDir: process.cwd(),
          contents: `
              import React, { act } from "react";
              import { createRoot } from "react-dom/client";
              import { NuqsAdapter } from "nuqs/adapters/react";
              import { AgentPageClient } from "./src/app/agent/[agentName]/AgentPageClient";

              globalThis.IS_REACT_ACT_ENVIRONMENT = true;
              let loaded = false;
              globalThis.fetch = async url => {
                if (url.endsWith("/threads")) return Response.json([{thread_id: "existing"}]);
                if (!url.endsWith("/threads/existing")) throw new Error("Unexpected request: " + url);
                loaded = true;
                return Response.json({thread_id: "existing", values: {
                  messages: [{messageType: "user", content: "Saved question"}]
                }});
              };
              try {
                const root = createRoot(document.getElementById("fixture"));
                await act(async () => root.render(
                  <NuqsAdapter><AgentPageClient agentName="demo" /></NuqsAdapter>
                ));
                if (!loaded) throw new Error("History was not requested");
                if (!document.getElementById("fixture").innerText.includes("Saved question")) {
                  throw new Error("Saved question was not displayed");
                }
                document.body.dataset.result = "pass";
              } catch (e) {
                document.body.dataset.result = e.message;
              }
           `,
        },
        loader: { ".css": "empty" },
        minify: true,
        bundle: true,
        write: false,
        format: "esm",
        jsx: "automatic",
        define: {
          "process.env": "{}",
          "process.env.NODE_ENV": '"development"',
        },
      });
      await writeFile(
        join(dir, "index.html"),
        `<!doctype html><div id="fixture"></div><script type="module">${outputFiles[0].text.replaceAll("</script", "<\\/script")}</script>`,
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
          `file://${join(dir, "index.html")}?agent=demo&threadId=existing`,
        ],
        { timeout: 25000, maxBuffer: 32 * 1024 * 1024 },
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
