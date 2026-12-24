package com.alibaba.agentrt;

import org.apache.rocketmq.client.apis.ClientConfiguration;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.StaticSessionCredentialsProvider;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.shaded.io.grpc.StatusRuntimeException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/** Optional HTTP wake hints for the legacy DurableHints topic. */
public final class RocketRelay {
    public static void main(String[] args) throws Exception {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                relay(args);
                return;
            } catch (ClientException
                    | IOException
                    | IllegalStateException
                    | StatusRuntimeException unavailable) {
                if (unavailable instanceof StatusRuntimeException rpc) {
                    switch (rpc.getStatus().getCode()) {
                        case UNAVAILABLE, DEADLINE_EXCEEDED, RESOURCE_EXHAUSTED, CANCELLED -> {}
                        default -> throw rpc;
                    }
                }
                // RocketMQ 5 reports startup route discovery failure as a failed service.
                if (unavailable instanceof IllegalStateException && unavailable.getCause() == null)
                    throw unavailable;
                if (unavailable instanceof AgentClient.ApiException api
                        && api.status < 500
                        && api.status != 429) throw api;
                System.err.println(
                        "Retrying relay after " + unavailable.getClass().getSimpleName());
                Thread.sleep(1000);
            }
        }
    }

    private static void relay(String[] args) throws Exception {
        var env = System.getenv();
        var agent =
                new AgentClient(
                        env.getOrDefault("AGENTRT_URL", "http://127.0.0.1:8100"),
                        () -> env.get("AGENTRT_RELAY_TOKEN"));
        var provider = ClientServiceProvider.loadService();
        String topic = env.getOrDefault("AGENTRT_TOPIC", "DurableHints");
        var builder =
                ClientConfiguration.newBuilder()
                        .setEndpoints(env.getOrDefault("AGENTRT_ROCKETMQ", "127.0.0.1:8081"))
                        .enableSsl(
                                Boolean.parseBoolean(
                                        env.getOrDefault("AGENTRT_ROCKETMQ_TLS", "true")));
        if (!env.getOrDefault("AGENTRT_MQ_ACCESS_KEY", "").isBlank())
            builder.setCredentialProvider(
                    new StaticSessionCredentialsProvider(
                            env.get("AGENTRT_MQ_ACCESS_KEY"), env.get("AGENTRT_MQ_SECRET_KEY")));
        var config = builder.build();
        if (args.length > 0 && args[0].equals("consume")) {
            try (var consumer =
                    provider.newSimpleConsumerBuilder()
                            .setClientConfiguration(config)
                            .setConsumerGroup(
                                    env.getOrDefault("AGENTRT_CONSUMER_GROUP", "DurableConsumers"))
                            .setSubscriptionExpressions(Map.of(topic, FilterExpression.SUB_ALL))
                            .setAwaitDuration(Duration.ofSeconds(5))
                            .build()) {
                System.out.println("Ready to receive");
                while (!Thread.currentThread().isInterrupted()) {
                    for (var message : consumer.receive(16, Duration.ofSeconds(30))) {
                        var data =
                                Wire.JSON.readTree(
                                        StandardCharsets.UTF_8
                                                .decode(message.getBody())
                                                .toString());
                        var key = data.required("messageId").asText();
                        agent.invoke(
                                "admin/wake",
                                Wire.object()
                                        .put("messageId", key)
                                        .put("sessionId", data.required("sessionId").asText())
                                        .put("turnId", data.required("turnId").asText())
                                        .put("generation", data.required("generation").asLong()));
                        consumer.ack(message);
                        System.out.println("Wake confirmed " + key);
                    }
                }
            }
            return;
        }
        try (var producer =
                provider.newProducerBuilder()
                        .setClientConfiguration(config)
                        .setTopics(topic)
                        .build()) {
            while (!Thread.currentThread().isInterrupted()) {
                var items = agent.invoke("admin/poll", Wire.object()).required("items");
                if (items.isEmpty()) Thread.sleep(500);
                for (var item : items) {
                    var hint = item.required("hint");
                    var key = hint.required("messageId").asText();
                    var message =
                            provider.newMessageBuilder()
                                    .setTopic(topic)
                                    .setKeys(key)
                                    .setBody(Wire.JSON.writeValueAsBytes(hint))
                                    .build();
                    producer.send(message);
                    agent.invoke(
                            "admin/ack",
                            Wire.object()
                                    .put("messageId", key)
                                    .put("receipt", item.required("receipt").asText()));
                    System.out.println("Published " + key);
                }
            }
        }
    }
}
