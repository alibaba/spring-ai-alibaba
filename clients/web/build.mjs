// Both hosts serve the same chat application. The page selects a same-origin API.
import { createRequire } from "node:module";
import { readFile, writeFile, mkdir } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { resolve } from "node:path";
const root = fileURLToPath(new URL("../../", import.meta.url));
const web = resolve(root, "clients/web");
const cloud = process.argv.includes("--cloud");
const { build } = createRequire(
  resolve(
    root,
    cloud ? "cloud-agents/control-plane/console/package.json" : "package.json",
  ),
)("esbuild");
const output = resolve(
  root,
  cloud ? "cloud-agents/control-plane/ui" : "app-server/dist",
);
await mkdir(output, { recursive: true });
await build({
  entryPoints: [resolve(web, "src/chat.ts")],
  bundle: true,
  platform: "browser",
  format: "esm",
  outfile: resolve(output, cloud ? "chat.js" : "chat.bundle.js"),
  alias: {
    "@agentrt/agent-sdk": resolve(root, "sdk/agent/typescript/src/index.ts"),
    "@agentrt/runtime-sdk": resolve(root, "sdk/agent/runtime-ts/src/index.ts"),
    "@agentrt/protocol": resolve(root, "runtime/protocol/src/index.ts"),
  },
});
const html = await readFile(resolve(web, "public/index.html"), "utf8");
await writeFile(
  resolve(output, cloud ? "chat.html" : "index.html"),
  cloud
    ? html
        .replace('data-mode="local"', 'data-mode="cloud"')
        .replaceAll("Agent App Server", "Cloud Agents")
    : html,
);
const css = await Promise.all(
  ["chat", "placement"].map((name) =>
    readFile(resolve(web, "public/" + name + ".css"), "utf8"),
  ),
);
await writeFile(resolve(output, "chat.css"), css.join("\n"));
