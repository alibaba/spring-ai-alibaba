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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.ObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PlatformDirectoryTest {
    @TempDir Path path;

    @Test
    void signedRevocationSurvivesReorderingAndRestart() throws Exception {
        var token = "Bearer token";
        var login =
                (ObjectNode)
                        DurableJson.value(
                                Map.of(
                                        "user",
                                        "person",
                                        "kind",
                                        "login",
                                        "username",
                                        "visitor",
                                        "fingerprint",
                                        ObjectStore.digest(
                                                "token".getBytes(StandardCharsets.UTF_8)),
                                        "revision",
                                        1));
        var first = DurableJson.value(List.of(Map.of("payload", login)));
        var revoked =
                DurableJson.value(
                        List.of(
                                Map.of(
                                        "payload",
                                        login.deepCopy().put("revoked", true).put("revision", 2))));
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("key".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var tag = mac.doFinal(("managed-platform-v1\n" + revoked).getBytes(StandardCharsets.UTF_8));
        var bytes =
                (HexFormat.of().formatHex(tag) + "\n" + revoked).getBytes(StandardCharsets.UTF_8);
        try (var records = JdbcRecordStore.sqlite(path.resolve("events.db"))) {
            var dir = new PlatformDirectory(records);
            dir.apply(first);
            assertEquals("visitor", dir.account("person", token).get("username").asText());
            assertThrows(SecurityException.class, () -> PlatformChanges.verify(bytes, "another"));
            dir.apply(PlatformChanges.verify(bytes, "key"));
            dir.apply(revoked);
        }
        try (var records = JdbcRecordStore.sqlite(path.resolve("events.db"))) {
            var dir = new PlatformDirectory(records);
            dir.apply(first);
            assertThrows(SecurityException.class, () -> dir.account("person", token));
            assertNull(dir.account("person", "Bearer unknown"));
        }
    }
}
