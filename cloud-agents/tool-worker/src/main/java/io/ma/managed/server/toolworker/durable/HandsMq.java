/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.ma.managed.server.toolworker.durable;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.ma.managed.server.durable.ManagedMq;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.apache.rocketmq.client.apis.ClientException;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.LitePushConsumer;
import org.apache.rocketmq.client.apis.message.MessageView;
import org.apache.rocketmq.client.apis.producer.Producer;

/** Shared Lite subscriptions, partitioned by execution. The Runtime grants each attempt. */
final class HandsMq implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(HandsMq.class.getName());
    private final ManagedMq mq;
    private final RuntimeHands hands;
    private final String prefix;
    private final String target;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();
    private final ClientServiceProvider provider = ClientServiceProvider.loadService();
    private Producer updates;
    private LitePushConsumer commands;
    private LitePushConsumer controls;

    HandsMq(ManagedMq mq, String token, RuntimeHands hands, String target) {
        this.target = target;
        this.mq = mq;
        this.hands = hands;
        this.prefix = mq.namespace() + "-";
        try {
            key =
                    new SecretKeySpec(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(
                                            ("agentrt.v1/hands-updates/" + token)
                                                    .getBytes(StandardCharsets.UTF_8)),
                            "AES");
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    void start() {
        try {
            updates =
                    provider.newProducerBuilder()
                            .setClientConfiguration(mq.configuration())
                            .setTopics(prefix + "hands-updates")
                            .build();
            controls = subscribe("hands-controls", "hands-worker-controls");
            commands = subscribe("hands-commands", "hands-worker");
        } catch (ClientException | RuntimeException failure) {
            close();
            throw new IllegalStateException("Hands subscriptions failed", failure);
        }
    }

    private LitePushConsumer subscribe(String topic, String group) throws ClientException {
        return provider.newLitePushConsumerBuilder()
                .setClientConfiguration(mq.configuration())
                .bindTopic(prefix + topic)
                .setConsumerGroup(prefix + group)
                .setMessageListener(msg -> consume(topic, msg))
                .build();
    }

    void send(JsonNode result) throws Exception {
        String id = result.required("executionId").asText();
        byte[] body = result.toString().getBytes(StandardCharsets.UTF_8);
        if (body.length > 1024 * 1024) {
            // Keep large payloads out of broker buffers.
            hands.report(result);
        } else {
            var iv = new byte[12];
            random.nextBytes(iv);
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] encrypted = cipher.doFinal(body);
            updates.send(
                    provider.newMessageBuilder()
                            .setTopic(prefix + "hands-updates")
                            .setLiteTopic(id)
                            .setKeys(result.required("receiptId").asText())
                            .setBody(
                                    ByteBuffer.allocate(iv.length + encrypted.length)
                                            .put(iv)
                                            .put(encrypted)
                                            .array())
                            .build());
        }
    }

    private ConsumeResult consume(String type, MessageView message) {
        if (!hands.isRunning()) return ConsumeResult.FAILURE;
        try {
            var hint =
                    DurableJson.parse(StandardCharsets.UTF_8.decode(message.getBody()).toString());
            String id = hint.required("executionId").asText();
            if (!type.equals(hint.required("type").asText())
                    || !target.equals(hint.required("target").asText())
                    || message.getLiteTopic().filter(id::equals).isEmpty())
                return ConsumeResult.FAILURE;
            JsonNode result =
                    hands.claim(
                            DurableJson.value(
                                    Map.of(
                                            "sessionId",
                                            hint.required("sessionId"),
                                            "executionId",
                                            id,
                                            "dispatchId",
                                            hint.required("dispatchId"))));
            if (result == null) return ConsumeResult.SUCCESS;

            send(result);
            return ConsumeResult.SUCCESS;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            LOG.log(
                    System.Logger.Level.WARNING,
                    "Hands delivery failed: " + failure.getClass().getSimpleName());
        }
        return ConsumeResult.FAILURE;
    }

    @Override
    public synchronized void close() {
        for (var resource : new AutoCloseable[] {commands, controls, updates}) {
            if (resource != null) {
                try {
                    resource.close();
                } catch (Exception failure) {
                    LOG.log(System.Logger.Level.WARNING, "Closing Hands MQ client failed", failure);
                }
            }
        }
        commands = null;
        controls = null;
        updates = null;
    }
}
