import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { test } from "node:test";
import { suite, until } from "../e2e/lab.mjs";

test("RocketMQ 5 sends a hint for an admitted turn and wakes a second consumer", async (t) => {
  const s = await suite(t, { outbox: true });
  const relay = (mode) =>
    s.host(
      "java",
      [
        "-Duser.home=" + s.dir,
        "-jar",
        "workers/rocketmq-relay/target/rocketmq-relay-0.1.0.jar",
        mode,
      ],
      {
        AGENTRT_URL: s.server.url,
        AGENTRT_RELAY_TOKEN: s.tokens.relay,
        AGENTRT_ROCKETMQ_TLS: "false",
      },
    );
  const consumer = relay("consume");
  await until(() => consumer.logs.includes("Ready to receive"), 35000);
  const session = await s.user().createSession();
  await session.submit("never visible in queue");
  const publisher = relay("publish");
  await until(() => publisher.logs.includes("Published "), 35000);
  const id = publisher.logs.match(/Published ([a-f0-9-]+)/)[1];
  await until(() => consumer.logs.includes("Wake confirmed " + id), 35000);
  assert.equal((await s.rpc("relay", "admin", "poll", {})).items.length, 0);
  const broker = process.env.AGENTRT_TEST_BROKER;
  if (!broker) return;
  assert.match(broker, /^agentrt-rocket-\d+-broker$/);
  // Stop only the broker created by this isolated test. The durable queue remains usable.
  execFileSync("docker", ["stop", "-t", "2", broker]);
  const next = await s.user().createSession();
  const accepted = await next.submit("broker unavailable");
  assert.equal((await next.turn(accepted.turnId)).status, "queued");
  execFileSync("docker", ["start", broker]);
  await until(() => {
    const match = [...publisher.logs.matchAll(/Published ([a-f0-9-]+)/g)];
    return match.some(
      ([, key]) =>
        key !== id && consumer.logs.includes("Wake confirmed " + key),
    );
  }, 130000);
  assert.equal((await next.turn(accepted.turnId)).status, "queued");
  assert.equal((await next.runs()).items.length, 1);
});
