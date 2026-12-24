import test from "node:test";
import { readFileSync } from "node:fs";
import { parseEnv } from "node:util";
import { lab, port, address, until } from "../e2e/lab.mjs";
import { checkClients } from "../dual-mode.mjs";
test(
  "local clients share login profile and durable session",
  { timeout: 70000 },
  async (t) => {
    const l = lab(t),
      api = await port();
    const host = l.host("node", ["clients/cli/dist/index.js", "serve"], {
      AGENTRT_APP_HOME: l.dir,
      AGENTRT_LOCAL_PORT: String(api),
    });
    await until(() => host.logs.includes("Runtime http"));
    await checkClients({
      mode: "local",
      endpoint: address(api),
      agentId: "review",
      token: parseEnv(readFileSync(l.dir + "/local.env", "utf8")).AGENTRT_TOKEN,
      dir: l.dir,
    });
  },
);
