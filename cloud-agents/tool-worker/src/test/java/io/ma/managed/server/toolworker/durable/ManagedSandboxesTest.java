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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import io.ma.managed.server.web.managed.service.VaultCrypto;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedSandboxesTest {
    @TempDir Path directory;

    static ManagedProfile profile(String id) {
        var resolved =
                DurableJson.value(
                        Map.of(
                                "environment",
                                Map.of("type", "local"),
                                "definitionFiles",
                                Map.of("initial.txt", id)));
        var model =
                DurableJson.parse(
                        "{\"provider\":\"openai\",\"api\":\"openai-completions\",\"id\":\"fixture\",\"credentialEnv\":\"MANAGED_MODEL_TEST\"}");
        var tools =
                Map.of(
                        "shell",
                                new ManagedProfile.Tool(
                                        ManagedProfile.Kind.SANDBOX,
                                        DurableJson.value(
                                                Map.of(
                                                        "name",
                                                        "shell",
                                                        "parameters",
                                                        Map.of("type", "object"))),
                                        DurableJson.value(
                                                Map.of(
                                                        "kind",
                                                        "sandbox",
                                                        "operation",
                                                        "sandbox.exec")),
                                        ManagedProfile.Permission.ALLOW),
                        "batch",
                                new ManagedProfile.Tool(
                                        ManagedProfile.Kind.BATCH,
                                        DurableJson.value(
                                                Map.of(
                                                        "name",
                                                        "batch",
                                                        "parameters",
                                                        Map.of("type", "object"))),
                                        DurableJson.value(Map.of()),
                                        ManagedProfile.Permission.ALLOW));
        return new ManagedProfile(
                ManagedProfile.specification(
                        ManagedProfile.key("tenant", "namespace", id),
                        ManagedProfile.version(resolved, model, tools),
                        "fixture-v1"),
                "tenant",
                "namespace",
                "owner",
                resolved,
                model,
                tools);
    }

    private static VaultCrypto crypto() {
        var crypto = mock(VaultCrypto.class);
        when(crypto.encrypt(anyString())).thenAnswer(call -> "sealed:" + call.getArgument(0));
        when(crypto.decrypt(anyString()))
                .thenAnswer(call -> ((String) call.getArgument(0)).substring(7));
        return crypto;
    }

    private static void delete(RecordStore records, ManagedProfile profile) {
        records.transaction(
                ManagedProfileStore.primaryThread(profile.session().key()).storageKey(),
                tx -> {
                    tx.put("platform:lifecycle", DurableJson.value("deleted"));
                    tx.schedule(
                            "platform-sandbox-deletions",
                            profile.session().key().sessionId(),
                            tx.now(),
                            DurableJson.value(profile.session().key()));
                    return null;
                });
    }

    @Test
    void sharedChildRecoversOriginalWorkspaceAndDeletionWaitsForEveryUser() throws Exception {
        var root = profile("root");
        var child = profile("child");
        var platform = mock(ManagedRuntimeClient.class);
        when(platform.profile(root.session().key())).thenReturn(root);
        when(platform.profile(child.session().key())).thenReturn(child);
        var rootSettled = new AtomicBoolean(false);
        when(platform.call(eq("sandbox-settled"), any()))
                .thenAnswer(
                        call -> {
                            var payload = (Map<?, ?>) call.getArgument(1);
                            return DurableJson.value(
                                    Map.of(
                                            "settled",
                                            child.session().key().equals(payload.get("session"))
                                                    || rootSettled.get()));
                        });
        var localRoot = directory.resolve("sandboxes");
        var request =
                new ExecutionRequest(
                        "effect",
                        new ThreadKey(child.session().key(), "main"),
                        "run",
                        child.binding("shell", "platform")
                                .call(
                                        "call",
                                        DurableJson.value(
                                                Map.of(
                                                        "command",
                                                        "for i in $(seq 1 200); do [ -f gate ] &&"
                                                            + " break; sleep .05; done; [ -f gate ]"
                                                            + " || exit 1; printf done >> effects;"
                                                            + " cat initial.txt"))));
        try (var records = JdbcRecordStore.sqlite(directory.resolve("state.db"))) {
            records.transaction(
                    child.session().key().storageKey(),
                    tx -> {
                        tx.put("platform:sandbox-owner", DurableJson.value(root.session().key()));
                        return null;
                    });
            Path original;
            String handle;
            try (var first = new ManagedSandboxes(records, crypto(), platform, localRoot, true)) {
                assertEquals(root.binding().definitionVersion(), first.binding(child).version());
                var executor = first.executor(child, child.binding("shell", "platform"));
                executor.validateStart(request);
                assertThrows(DurableException.class, () -> executor.query(request, null));
                assertThrows(DurableException.class, () -> executor.cancel(request, null));
                assertNull(records.transaction(first.binding(child).key(), tx -> tx.get("")));
                try (var directories = Files.list(localRoot)) {
                    assertEquals(0, directories.count());
                }
                handle = executor.startExecution(request).handle();
                try (var directories = Files.list(localRoot)) {
                    original = directories.findFirst().orElseThrow();
                }
                assertEquals("root", Files.readString(original.resolve("initial.txt")));
            }
            assertTrue(Files.isDirectory(original));
            Files.writeString(original.resolve("gate"), "go");
            try (var replacement =
                    new ManagedSandboxes(records, crypto(), platform, localRoot, true)) {
                var executor = replacement.executor(child, child.binding("shell", "platform"));
                long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
                var result = executor.query(request, handle);
                while (!result.state().terminal() && System.nanoTime() < deadline) {
                    Thread.sleep(25);
                    result = executor.query(request, handle);
                }
                assertEquals(ExecutionState.SUCCEEDED, result.state());
                assertEquals("done", Files.readString(original.resolve("effects")));
                assertTrue(executor.output(request, 0).terminal());
                delete(records, child);
                replacement.tick();
                assertTrue(Files.isDirectory(original));
                delete(records, root);
                replacement.tick();
                assertTrue(Files.isDirectory(original));
                rootSettled.set(true);
                delete(records, root);
                replacement.tick();
                assertFalse(Files.exists(original));
                delete(records, root);
                replacement.tick();
                assertEquals(
                        "completed",
                        records.transaction(
                                ManagedProfileStore.primaryThread(root.session().key())
                                        .storageKey(),
                                tx -> tx.get("platform:cleanup").asText()));
            }
        }
    }

    @Test
    void sharedOwnershipAcceptsTheSupportedEightLevelsAndRejectsDeeperChains() {
        var platform = mock(ManagedRuntimeClient.class);
        var root = profile("level-8");
        when(platform.profile(root.session().key())).thenReturn(root);
        try (var records = JdbcRecordStore.sqlite(directory.resolve("depth.db"));
                var sandboxes =
                        new ManagedSandboxes(
                                records, crypto(), platform, directory.resolve("unused"), false)) {
            for (int i = 0; i < 8; i++) {
                var child = profile("level-" + i).session().key();
                var parent = profile("level-" + (i + 1)).session().key();
                records.transaction(
                        child.storageKey(),
                        tx -> {
                            tx.put("platform:sandbox-owner", DurableJson.value(parent));
                            return null;
                        });
            }
            assertEquals(
                    root.session().key().sessionId(), sandboxes.binding(profile("level-0")).id());
            records.transaction(
                    root.session().key().storageKey(),
                    tx -> {
                        tx.put(
                                "platform:sandbox-owner",
                                DurableJson.value(profile("level-9").session().key()));
                        return null;
                    });
            assertThrows(SecurityException.class, () -> sandboxes.binding(profile("level-0")));
        }
    }

    @Test
    void usesCanonicalCloudEnvironmentWithoutImplicitReplacement() {
        var environment =
                DurableJson.parse(
                        """
                        {"type":"cloud","config":{"apiKey":"fixture-secret","apiBaseUrl":"https://api.example",
                         "envdBaseUrl":"https://envd.example","templateId":"template","workspaceRoot":"/project",
                         "timeoutSeconds":900}}
                        """);
        var options = ManagedSandboxes.cloudOptions(environment);
        assertEquals("https://api.example", options.getApiBaseUrl());
        assertEquals("https://envd.example", options.getEnvdBaseUrl());
        assertEquals("template", options.getTemplateId());
        assertEquals("/project", options.getWorkspaceRoot());
        assertEquals(900, options.getSandboxTimeoutSeconds());
        assertFalse(options.isRecreateOnConnectFailure());
        assertThrows(
                IllegalArgumentException.class,
                () -> ManagedSandboxes.cloudOptions(DurableJson.parse("{\"type\":\"local\"}")));
    }
}
