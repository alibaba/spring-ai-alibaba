import { createRequire } from "node:module";
import type { MessageView } from "rocketmq-client-nodejs";

// Load the native checksum module only in Cloud deployments.
export function rocketmq(env: NodeJS.ProcessEnv) {
  const endpoints = env.AGENTRT_ROCKETMQ;
  if (!endpoints) throw Error("Set AGENTRT_ROCKETMQ for managed dispatch");
  const accessKey = env.AGENTRT_MQ_ACCESS_KEY;
  const accessSecret = env.AGENTRT_MQ_SECRET_KEY;
  if (!!accessKey !== !!accessSecret) throw Error("Incomplete MQ credentials");
  const config = {
    endpoints,
    namespace: "",
    sslEnabled: env.AGENTRT_ROCKETMQ_TLS !== "false",
    sessionCredentials:
      accessKey && accessSecret ? { accessKey, accessSecret } : undefined,
  };
  const prefix = (env.AGENTRT_MQ_NAMESPACE ?? "managed") + "-";
  const sdk: typeof import("rocketmq-client-nodejs") = createRequire(
    import.meta.url,
  )("rocketmq-client-nodejs");
  return {
    prefix,
    async producer() {
      const p = new sdk.Producer({
        ...config,
        topics: [
          "turn-ready",
          "turn-owner",
          "hands-commands",
          "hands-controls",
        ].map((t) => prefix + t),
      });
      await p.startup();
      return p;
    },
    async ready() {
      const c = new sdk.SimpleConsumer({
        ...config,
        consumerGroup: prefix + "turn-ready-runner",
        subscriptions: new Map([[prefix + "turn-ready", "*"]]),
        awaitDuration: 5000,
      });
      await c.startup();
      return c;
    },
    async subscribe(
      topic: "turn-owner" | "hands-updates",
      handle: (message: MessageView) => Promise<void>,
      instance?: string,
    ) {
      if (topic === "turn-owner" && !instance) throw Error("Missing owner");
      // Only hands-brain is provisioned as a wildcard subscription.
      const c = await new sdk.LitePushConsumerBuilder()
        .setClientConfiguration(config)
        .bindTopic(prefix + topic)
        .setConsumerGroup(prefix + (instance ? "turn-owner" : "hands-brain"))
        .setMessageListener({
          async consume(message) {
            try {
              if (
                !message.liteTopic ||
                (instance && message.liteTopic !== instance)
              )
                throw Error("Wrong LiteTopic");
              await handle(message);
              return sdk.ConsumeResult.SUCCESS;
            } catch {
              console.warn("Rejected " + topic + " delivery");
              return sdk.ConsumeResult.FAILURE;
            }
          },
        })
        .build();
      try {
        if (instance) await c.subscribeLite(instance);
        return c;
      } catch (error) {
        await c.close();
        throw error;
      }
    },
  };
}
