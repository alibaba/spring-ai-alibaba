import test from "node:test";
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { setImmediate as tick } from "node:timers/promises";

const load = createRequire(
  new URL("../../runtime/rocketmq/package.json", import.meta.url),
);

// Exercise the installed SDK and the same lifecycle used by both Lite consumers.
// Delay the first broker response, so an unpatched client reliably loses its
// instance subscription even when the test machine is otherwise idle.
test("the initial LiteTopic sync completes before Pi can register its owner", async (t) => {
  const { LiteConsumerSupport } = load(
    "rocketmq-client-nodejs/dist/consumer/LiteConsumerSupport.js",
  );
  const resource = { getName: () => "turn-owner" };
  const consumer = new LiteConsumerSupport(
    {
      isRunning: () => true,
      getLogger: () => ({ info() {}, error() {} }),
    },
    resource,
    resource,
  );
  t.after(() => consumer.shutdown());
  const barrier = Promise.withResolvers();
  const subscriptions = [];
  consumer.syncLiteSubscription = async (_, topics) => {
    if (!topics.length) await barrier.promise;
    subscriptions.push(topics);
  };
  const ready = consumer
    .startConsumer(async () => {})
    .then(() => consumer.subscribeLite("pi-1"));
  await tick();
  barrier.resolve();
  await ready;
  assert.deepEqual(subscriptions, [[], ["pi-1"]]);
});
