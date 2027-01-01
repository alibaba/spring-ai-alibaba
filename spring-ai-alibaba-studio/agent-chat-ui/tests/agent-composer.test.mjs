import assert from "node:assert/strict";
import { execFile, spawnSync } from "node:child_process";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { promisify } from "node:util";
import { build } from "esbuild";

const chromium = process.env.CHROMIUM_BIN ?? "chromium";
const hasChromium = spawnSync(chromium, ["--version"]).status === 0;

test(
  "finishing a reply keeps the next draft in the agent composer",
  { skip: !hasChromium && "Chromium is not installed" },
  async () => {
    const { outputFiles } = await build({
      stdin: {
        loader: "jsx",
        resolveDir: process.cwd(),
        contents: `
          import { act } from "react";
          import { createRoot } from "react-dom/client";
          import { NuqsAdapter } from "nuqs/adapters/react";
          import { AgentPageClient } from "./src/app/agent/[agentName]/AgentPageClient";
          globalThis.IS_REACT_ACT_ENVIRONMENT = true;
          const sent = [];
          let reply;
          globalThis.fetch = async (url, options) => {
            if (url.endsWith("/run_sse")) {
              sent.push(JSON.parse(options.body).newMessage.content);
              return new Response(new ReadableStream({ start(c) { reply = c; } }));
            }
            if (url.endsWith("/threads")) {
              return Response.json(options?.method === "POST" ? { thread_id: "A" } : []);
            }
            if (url.endsWith("/threads/A")) return Response.json({ values: { messages: [] } });
            throw Error("unexpected request: " + url);
          };
          const root = createRoot(document.getElementById("fixture"));
          const input = () => document.querySelector("textarea");
          const type = (text) => act(async () => {
            const setter = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, "value").set;
            setter.call(input(), text);
            input().dispatchEvent(new Event("input", { bubbles: true }));
          });
          try {
            await act(async () => root.render(
              <NuqsAdapter><AgentPageClient agentName="agent" /></NuqsAdapter>
            ));
            await type("first");
            await act(async () => input().form.requestSubmit());
            if (!reply || input().disabled) throw Error("composer unavailable during reply");
            await act(async () => {
              reply.enqueue(new TextEncoder().encode('data: {"chunk":"reply started"}\\n\\n'));
            });
            if (!document.getElementById("fixture").textContent.includes("reply started")) {
              throw Error("reply was not rendered");
            }
            await type("next draft");
            await act(async () => input().form.requestSubmit());
            await act(async () => reply.close());
            if (sent.length !== 1 || sent[0] !== "first") throw Error("wrong message sent");
            if (input().value !== "next draft") throw Error("draft lost when reply finished");
            document.body.dataset.result = "pass";
          } catch (error) {
            document.body.dataset.result = error.message;
          }
        `,
      },
      define: { "process.env": "{}", "process.env.NODE_ENV": '"development"' },
      loader: { ".css": "empty" },
      jsx: "automatic",
      bundle: true,
      minify: true,
      format: "esm",
      write: false,
    });
    const dir = await mkdtemp(join(tmpdir(), "agent-composer-"));
    try {
      const html = join(dir, "index.html");
      await writeFile(
        html,
        `<!doctype html><div id="fixture"></div>
        <script type="module">${outputFiles[0].text.replaceAll("</script", "<\\/script")}</script>`,
      );
      const { stdout } = await promisify(execFile)(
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
          `file://${html}`,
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
