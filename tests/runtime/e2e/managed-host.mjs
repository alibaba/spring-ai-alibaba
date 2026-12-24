// Private test process. Its store survives restarting this host and the external Spring AI worker.
import { once } from "node:events";
import { openDatabase } from "../../../runtime/storage/dist/index.js";
import { DurableRuntime } from "../../../runtime/core/dist/index.js";
import { httpHost } from "../../../runtime/server/dist/server.js";
import { modelRoute } from "../../../tools/runtime/model-routes.mjs";
import { fixture } from "./fixture.mjs";
const model = await fixture();
model.options.calls = ["memory"];
model.options.arguments = JSON.stringify({
  storeId: "notes",
  operation: "get",
  path: "work.md",
});
const rt = new DurableRuntime(
  await openDatabase(process.env.TEST_DATABASE),
  [],
  1600,
);
const host = httpHost(rt, {
  platformKey: process.env.AGENTRT_PLATFORM_KEY,
  tokens: {
    [process.env.AGENTRT_TOKEN]: {
      kind: "worker",
      tenant: "tenant",
      subject: "java",
      harnesses: [process.env.TEST_HARNESS],
      modelRoutes: [
        modelRoute({
          id: "fixture",
          provider: "openai",
          api:
            process.env.TEST_HARNESS === "codex"
              ? "openai-responses"
              : "openai-completions",
          credentialEnv: "MANAGED_MODEL_FIXTURE",
        }),
      ],
    },
  },
});
host.listen(0, "127.0.0.1");
await once(host, "listening");
console.log(
  JSON.stringify({
    url: "http://127.0.0.1:" + host.address().port,
    model: model.url + "/v1",
  }),
);
