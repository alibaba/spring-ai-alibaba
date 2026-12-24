// Copyright 2024-2026 the original author or authors. Apache-2.0.
// A single, operator-triggered readiness check. Never run paid inference in a liveness probe.
import { setTimeout as sleep } from "node:timers/promises";
import { pathToFileURL } from "node:url";
import { ManagedAgentClient } from "../../sdk/agent/typescript/dist/index.js";

export async function checkPi(client, agentId, expected, prompt) {
  if (!agentId || !expected)
    throw Error("Set AGENTRT_PROBE_AGENT and AGENTRT_PROBE_MARKER");
  const session = await client.createSession({ agentId });
  const view = await session.view();
  const { harness, harnessVersion } = view.executionResources ?? {};
  if (harness !== "pi" || harnessVersion !== "1.10.0")
    throw Error("Expected managed Pi 1.10.0");
  const { turnId } = await session.submit(
    prompt ??
      "Use read_resource to read skills/review/SKILL.md and reply with the exact text of its last line. Do not call any other tool.",
  );
  console.log("Checking Pi", { sessionId: session.sessionId, turnId });
  const until = Date.now() + 120_000;
  while (Date.now() < until) {
    const run = await session.run(turnId);
    if (run.status === "SUCCEEDED") {
      const { operations } = await session.evaluation(turnId);
      const completed = operations.filter((op) => op.status === "succeeded");
      if (
        completed.filter((op) => op.kind === "model").length < 2 ||
        !completed.some(
          (op) => op.kind === "tool" && op.name === "read_resource",
        ) ||
        !JSON.stringify(run.output).includes(expected)
      )
        throw Error(
          "Pi did not complete a model, tool, model round trip with the expected marker",
        );
      await session.lifecycle("archived");
      console.log(
        "Managed Pi",
        harnessVersion,
        "model and tool readiness verified",
      );
      return;
    }
    if (["FAILED", "CANCELLED"].includes(run.status))
      throw Error("Pi readiness Turn " + run.status);
    await sleep(500);
  }
  throw Error("Timed out waiting for the Pi readiness Turn");
}

if (
  process.argv[1] &&
  pathToFileURL(process.argv[1]).href === import.meta.url
) {
  const env = process.env;
  if (!env.AGENTRT_URL || !env.AGENTRT_TOKEN)
    throw Error("Set AGENTRT_URL and AGENTRT_TOKEN for the probe identity");
  const client = await ManagedAgentClient.connect(env.AGENTRT_URL, env.AGENTRT_TOKEN, {
    tenant: env.AGENTRT_TENANT,
    namespace: env.AGENTRT_NAMESPACE,
  });
  await checkPi(
    client,
    env.AGENTRT_PROBE_AGENT,
    env.AGENTRT_PROBE_MARKER,
    env.AGENTRT_PROBE_PROMPT,
  );
}
