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
package io.ma.managed.server.durable;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.store.RecordStore;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Project work only after its admission commits, including timer and child admissions. */
public final class ManagedActivity {
    public static final String QUEUE = "platform-activity-v1";
    public static final String ROOT = "platform:activity-parent";
    public static final String WATCH = "platform:watch:";
    public static final String DELIVERY = "platform:delivery:";

    private ManagedActivity() {}

    public record Target(SessionKey key, String run) {}

    public static String bucket(String user) {
        return "platform-inbox:" + DurableJson.hash(user);
    }

    public static void track(
            RecordStore.Transaction tx, SessionKey key, String run, JsonNode actor) {
        var parent = tx.get(ROOT);
        if (parent != null) {
            var target = DurableJson.convert(parent, Target.class);
            enqueue(tx.scope(ManagedProfileStore.primaryThread(target.key()).storageKey()), target);
            return;
        }
        if (key.sessionId().startsWith("child-")) return;
        enqueue(tx, new Target(key, run));
        if (actor.has("source")) {
            String id =
                    UUID.nameUUIDFromBytes(
                                    DurableJson.hash(List.of(key, run, actor.get("source")))
                                            .getBytes(StandardCharsets.UTF_8))
                            .toString();
            tx.put(
                    DELIVERY + run,
                    DurableJson.value(
                            Map.of(
                                    "id",
                                    id,
                                    "runId",
                                    run,
                                    "sessionId",
                                    key.sessionId(),
                                    "channel",
                                    actor.path("source").path("channel").asText(),
                                    "state",
                                    "WAITING",
                                    "attempts",
                                    0,
                                    "createdAt",
                                    tx.now())));
        }
    }

    public static void enqueue(RecordStore.Transaction tx, Target target) {
        String revision = UUID.randomUUID().toString();
        tx.put(WATCH + target.run(), DurableJson.value(revision));
        var card = tx.get("platform:directory");
        if (card != null) {
            String ref = "watch:" + target.key().sessionId() + ":" + target.run();
            tx.scope(bucket(card.required("owner").asText())).put(ref, DurableJson.value(target));
            var members = tx.get(ManagedAccess.MEMBERS);
            if (members != null)
                members.fieldNames()
                        .forEachRemaining(
                                id -> tx.scope(bucket(id)).put(ref, DurableJson.value(target)));
        }
        tx.schedule(QUEUE, target.run(), tx.now(), DurableJson.value(target));
    }
}
