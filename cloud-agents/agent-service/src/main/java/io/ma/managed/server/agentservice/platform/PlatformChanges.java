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
package io.ma.managed.server.agentservice.platform;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.ma.managed.server.durable.ManagedMq;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.consumer.ConsumeResult;
import org.apache.rocketmq.client.apis.consumer.FilterExpression;
import org.apache.rocketmq.client.apis.consumer.FilterExpressionType;
import org.apache.rocketmq.client.apis.consumer.PushConsumer;

/** The consumer group shares one Durable store. Use a background scan to repair stale scopes. */
final class PlatformChanges implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger(PlatformChanges.class.getName());
    private final ManagedSessions sessions;
    private final PushConsumer consumer;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private long nextScan;
    private long retrySeconds = 2;

    PlatformChanges(
            ManagedMq mq, String secret, PlatformDirectory directory, ManagedSessions sessions)
            throws Exception {
        this.sessions = sessions;
        consumer =
                ClientServiceProvider.loadService()
                        .newPushConsumerBuilder()
                        .setClientConfiguration(mq.configuration())
                        .setConsumerGroup(mq.namespace() + "-platform-projection")
                        .setSubscriptionExpressions(
                                Map.of(
                                        mq.namespace() + "-platform-changes",
                                        new FilterExpression("*", FilterExpressionType.TAG)))
                        .setMessageListener(
                                message -> {
                                    try {
                                        var body = message.getBody();
                                        byte[] bytes = new byte[body.remaining()];
                                        body.get(bytes);
                                        directory.apply(verify(bytes, secret));
                                        return ConsumeResult.SUCCESS;
                                    } catch (Exception error) {
                                        LOG.log(
                                                System.Logger.Level.WARNING,
                                                "Platform change rejected",
                                                error);
                                        return ConsumeResult.FAILURE;
                                    }
                                })
                        .build();
        worker.scheduleWithFixedDelay(this::reconcile, 1, 2, TimeUnit.SECONDS);
    }

    static JsonNode verify(byte[] bytes, String secret) throws GeneralSecurityException {
        if (bytes.length <= 65 || bytes[64] != '\n' || secret.isBlank())
            throw new SecurityException("Invalid envelope");
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), mac.getAlgorithm()));
        mac.update("managed-platform-v1\n".getBytes(StandardCharsets.UTF_8));
        mac.update(bytes, 65, bytes.length - 65);
        if (!MessageDigest.isEqual(
                mac.doFinal(),
                HexFormat.of().parseHex(new String(bytes, 0, 64, StandardCharsets.US_ASCII))))
            throw new SecurityException("Invalid producer signature");
        return DurableJson.parse(new String(bytes, 65, bytes.length - 65, StandardCharsets.UTF_8));
    }

    private void reconcile() {
        try {
            if (System.currentTimeMillis() < nextScan) return;
            sessions.revisions.catchUp();
            sessions.reconcilePolicies();
            retrySeconds = 2;
            nextScan = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(30);
        } catch (RuntimeException error) {
            nextScan = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(retrySeconds);
            retrySeconds = Math.min(60, retrySeconds * 2);
            LOG.log(
                    System.Logger.Level.WARNING,
                    "Control Plane reconciliation pending: " + error.getMessage());
        }
    }

    public void close() throws IOException {
        worker.shutdownNow();
        consumer.close();
    }
}
