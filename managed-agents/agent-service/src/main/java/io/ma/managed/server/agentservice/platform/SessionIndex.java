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
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.durable.ManagedMq;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.apache.rocketmq.client.apis.ClientServiceProvider;
import org.apache.rocketmq.client.apis.producer.Producer;

/** Transactional outbox of management summaries. A newer complete snapshot
 * can replace an unsent one. Execution never waits for the management view. */
final class SessionIndex implements AutoCloseable {
    static final String QUEUE = "platform-session-index";
    private static final String PART = "platform:index";
    private final RecordStore records;
    private final ManagedMq mq;
    private final String secret;
    private Producer producer;

    SessionIndex(RecordStore records, ManagedMq mq, String secret) {
        this.records = records;
        this.mq = mq;
        this.secret = secret;
    }

    // Existing Sessions may predate publication of lifecycle events. Include
    // only Sessions whose original principal can be established locally.
    static void backfill(RecordStore.Transaction tx, ManagedProfile profile) {
        if (tx.get(PART) != null || tx.get("platform:createdAt") == null) return;
        var principal = tx.get("platform:principal");
        if (principal != null) {
            register(tx, profile, principal.asText());
            return;
        }
        var policy =
                ManagedProfileStore.currentPolicy(
                        tx.scope(
                                ManagedProfileStore.primaryThread(profile.session().key())
                                        .storageKey()));
        if (policy == null) return;
        if (policy.hasNonNull("principal"))
            register(tx, profile, policy.required("principal").asText());
        else if (policy.hasNonNull("application_id"))
            register(tx, profile, "application:" + policy.required("application_id").asText());
        else if (policy.path("humans").size() == 1)
            register(tx, profile, "platform-user:" + policy.path("humans").fieldNames().next());
    }

    static void register(RecordStore.Transaction tx, ManagedProfile profile, String principal) {
        var session = profile.resolved().path("session");
        if (session.path("agentId").asText().isBlank() || session.path("agentVersion").asInt() <= 0)
            return;
        var key = profile.session().key();
        tx.put(
                PART,
                DurableJson.value(
                        Map.of(
                                "id",
                                key.sessionId(),
                                "agentId",
                                session.required("agentId"),
                                "agentVersion",
                                session.required("agentVersion"),
                                "tenant",
                                profile.tenant(),
                                "namespace",
                                profile.namespace(),
                                "principal",
                                principal,
                                "createdAt",
                                tx.get("platform:createdAt"))));
        changed(tx, key);
    }

    static void changed(RecordStore.Transaction tx, SessionKey key) {
        var previous = tx.get(PART);
        if (previous == null) return;
        var next = (ObjectNode) previous.deepCopy();
        var lifecycle =
                tx.scope(ManagedProfileStore.primaryThread(key).storageKey())
                        .get("platform:lifecycle");
        var metadata = tx.get("platform:metadata");
        String status = lifecycle == null ? "active" : lifecycle.asText();
        next.put(
                "title",
                metadata == null || "deleted".equals(status)
                        ? ""
                        : metadata.path("title").asText(""));
        next.put("status", status)
                .put("revision", previous.path("revision").asLong() + 1)
                .put("updatedAt", tx.now());
        tx.put(PART, next);
        tx.schedule(QUEUE, key.sessionId(), tx.now(), next);
    }

    static byte[] sign(JsonNode payload, String secret) throws GeneralSecurityException {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), mac.getAlgorithm()));
        mac.update("managed-session-v1\n".getBytes(StandardCharsets.UTF_8));
        String json = payload.toString();
        return (HexFormat.of().formatHex(mac.doFinal(json.getBytes(StandardCharsets.UTF_8)))
                        + "\n"
                        + json)
                .getBytes(StandardCharsets.UTF_8);
    }

    void publish() {
        for (var work : records.ready(QUEUE, 64)) {
            var client = ClientServiceProvider.loadService();
            String topic = mq.namespace() + "-session-changes";
            try {
                if (producer == null)
                    producer =
                            client.newProducerBuilder()
                                    .setClientConfiguration(mq.configuration())
                                    .setTopics(topic)
                                    .build();
                producer.send(
                        client.newMessageBuilder()
                                .setTopic(topic)
                                .setKeys(work.workId())
                                .setBody(sign(work.value(), secret))
                                .build());
            } catch (Exception e) {
                System.getLogger(getClass().getName())
                        .log(System.Logger.Level.WARNING, "Session index delivery pending", e);
                return;
            }
            acknowledge(records, work);
        }
    }

    static void acknowledge(RecordStore records, RecordStore.Work work) {
        records.transaction(
                work.scope(),
                tx -> {
                    var current = tx.get(PART);
                    if (current != null
                            && current.path("revision").asLong()
                                    == work.value().path("revision").asLong())
                        tx.schedule(QUEUE, work.workId(), -1, null);
                    return null;
                });
    }

    @Override
    public void close() throws IOException {
        if (producer != null) producer.close();
    }
}
