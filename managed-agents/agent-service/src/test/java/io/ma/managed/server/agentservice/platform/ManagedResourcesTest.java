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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedResourcesTest {
    @TempDir Path directory;

    @Test
    void binaryResourcesAreScopedAndImmutableAcrossRestart() {
        var key = new SessionKey("tenant", "session");
        var foreign = new SessionKey("other", "session");
        byte[] bytes = {0, 1, (byte) 255, 42};
        var payload =
                DurableJson.value(
                        Map.of(
                                "name",
                                "report.bin",
                                "base64",
                                Base64.getEncoder().encodeToString(bytes)));
        String id;
        try (var store = JdbcRecordStore.sqlite(directory.resolve("resources.db"))) {
            var resources = new ManagedResources(store, new RecordObjectStore(store));
            var file = DurableJson.value(resources.request(key, "file.put", payload, "upload"));
            id = file.required("id").asText();
            assertFalse(file.has("object"));
            assertEquals(
                    DurableJson.hash(file),
                    DurableJson.hash(resources.request(key, "file.put", payload, "upload")));
            assertThrows(
                    DurableException.class,
                    () ->
                            resources.request(
                                    key,
                                    "file.put",
                                    DurableJson.value(
                                            Map.of(
                                                    "name",
                                                    "changed",
                                                    "base64",
                                                    payload.path("base64").asText())),
                                    "upload"));
            var artifact =
                    DurableJson.value(
                            resources.request(
                                    key,
                                    "artifact.publish",
                                    DurableJson.value(Map.of("fileId", id)),
                                    "publish"));
            var target = DurableJson.value(Map.of("id", artifact.path("id").asText()));
            resources.request(key, "artifact.delete", target, "delete");
            resources.request(key, "artifact.delete", target, "delete");
            assertEquals(
                    DurableJson.hash(artifact),
                    DurableJson.hash(
                            resources.request(
                                    key,
                                    "artifact.publish",
                                    DurableJson.value(Map.of("fileId", id)),
                                    "publish")));
            assertThrows(
                    DurableException.class,
                    () -> resources.request(key, "artifact.get", target, "read"));
        }
        try (var store = JdbcRecordStore.sqlite(directory.resolve("resources.db"))) {
            var resources = new ManagedResources(store, new RecordObjectStore(store));
            var target = DurableJson.value(Map.of("id", id));
            var content = DurableJson.value(resources.request(key, "file.content", target, "read"));
            assertArrayEquals(bytes, Base64.getDecoder().decode(content.path("base64").asText()));
            assertThrows(
                    DurableException.class,
                    () -> resources.request(foreign, "file.content", target, "read"));
        }
    }

    @Test
    void budgetRetriesKeepTheSameRevisionAfterALostResponse() {
        try (var store = JdbcRecordStore.sqlite(directory.resolve("budget.db"))) {
            var resources = new ManagedResources(store, new RecordObjectStore(store));
            var key = new SessionKey("tenant", "session");
            var payload = DurableJson.value(Map.of("maxModelCalls", 3, "expectedRevision", 0));
            var result = resources.request(key, "budget.set", payload, "update");
            assertEquals(
                    DurableJson.hash(result),
                    DurableJson.hash(resources.request(key, "budget.set", payload, "update")));
            assertEquals(1, DurableJson.value(result).path("revision").asInt());
            assertThrows(
                    DurableException.class,
                    () -> resources.request(key, "budget.set", payload, "other"));
        }
    }
}
