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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.web.managed.service.VaultCrypto;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedProfileTest {
    @TempDir Path directory;

    @Test
    void immutableAdmissionIsScopedAndPolicyChangesDoNotRewriteDefinition() {
        var crypto = mock(VaultCrypto.class);
        when(crypto.encrypt(anyString())).thenAnswer(call -> "sealed:" + call.getArgument(0));
        when(crypto.decrypt(anyString()))
                .thenAnswer(call -> ((String) call.getArgument(0)).substring(7));
        var resolved =
                DurableJson.value(
                        Map.of("agentSnapshot", Map.of("name", "test", "system", "private")));
        var model =
                DurableJson.value(
                        Map.of(
                                "provider",
                                "openai",
                                "id",
                                "fixture",
                                "api",
                                "openai-completions",
                                "credentialEnv",
                                "MANAGED_MODEL_TEST"));
        var session =
                ManagedProfile.specification(
                        ManagedProfile.key("tenant", "default", "session"),
                        ManagedProfile.version(resolved, model, Map.of()),
                        "native-v1");
        var profile =
                new ManagedProfile(
                        session, "tenant", "default", "owner", resolved, model, Map.of());
        assertNotEquals(session.key(), ManagedProfile.key("another-tenant", "default", "session"));
        try (var records = JdbcRecordStore.sqlite(directory.resolve("platform.db"))) {
            var backend = new TransactionalSessionBackend(records);
            var store = new ManagedProfileStore(records, crypto);
            var policy = DurableJson.value(Map.of("enabled", true));
            assertEquals(profile, store.admit(profile, policy));
            assertEquals(profile, store.admit(profile, policy));
            try (var api =
                    DurableRuntime.builder()
                            .backend(backend)
                            .definitionResolver((key, name) -> store.get(key).binding())
                            .build()) {
                var handle = api.createSession(session.key(), session.primaryBinding().harness());
                assertFalse(handle.snapshot().toString().contains("private"));
            }
            var revoked = DurableJson.value(Map.of("enabled", false));
            store.policy(session.key(), DurableJson.hash(policy), revoked);
            assertEquals(profile, store.get(session.key()));
            assertEquals(revoked, store.policy(session.key()));
            assertThrows(
                    DurableException.class,
                    () -> store.policy(session.key(), DurableJson.hash(policy), policy));
            assertThrows(
                    DurableException.class,
                    () -> store.get(ManagedProfile.key("another-tenant", "default", "session")));
        }
    }

    @Test
    void modelConfigurationOnlyAllowsAdmittedJavaProviderBindings() {
        var valid =
                DurableJson.parse(
                        "{\"provider\":\"openai\",\"id\":\"test\",\"api\":\"openai-responses\",\"credentialEnv\":\"MANAGED_MODEL_TEST\"}");
        ManagedModelBinding.validate(valid);
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ManagedModelBinding.validate(
                                DurableJson.parse(
                                        valid.toString()
                                                .replace("MANAGED_MODEL_TEST", "PI_MODEL_TEST"))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        ManagedModelBinding.validate(
                                DurableJson.parse(
                                        valid.toString()
                                                .replace("openai-responses", "unknown-api"))));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ManagedProfile(
                                ManagedProfile.specification(
                                        ManagedProfile.key("t", "n", "s"), "wrong", "v1"),
                                "t",
                                "n",
                                "o",
                                DurableJson.value(Map.of()),
                                valid,
                                Map.of()));
    }
}
