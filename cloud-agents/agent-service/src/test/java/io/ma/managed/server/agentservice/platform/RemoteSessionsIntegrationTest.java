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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedAccess;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.web.auth.JwtService;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.env.MockEnvironment;

@EnabledIfEnvironmentVariable(named = "MANAGED_RUNTIME_ROOT", matches = ".+")
class RemoteSessionsIntegrationTest {
    @TempDir Path dir;
    final String key = UUID.randomUUID().toString();
    final String token = UUID.randomUUID().toString();
    final Path root = Path.of(System.getenv("MANAGED_RUNTIME_ROOT"));
    final ManagedControlPlane control = mock(ManagedControlPlane.class);
    final HttpHeaders headers = new HttpHeaders();
    final JwtService jwt = new JwtService("fixture-signing-secret-of-at-least-thirty-two-bytes");
    Process node, worker;
    RemoteSessions bridge;
    ManagedSessions sessions;
    String url, model;
    String harness = "spring-ai";
    String admission = "active";
    static final String SID = "runtime-session";

    private Process start(String... command) throws Exception {
        var proc =
                new ProcessBuilder(command)
                        .directory(root.toFile())
                        .redirectError(ProcessBuilder.Redirect.INHERIT);
        proc.environment().put("AGENTRT_PLATFORM_KEY", key);
        proc.environment().put("AGENTRT_TOKEN", token);
        proc.environment().put("AGENTRT_MODEL", "fixture");
        proc.environment().put("AGENTRT_STREAM", Boolean.toString("spring-ai".equals(harness)));
        proc.environment().put("TEST_HARNESS", harness);
        proc.environment().put("AGENTRT_HARNESS", harness);
        proc.environment().put("TEST_DATABASE", dir.resolve("runtime.db").toString());
        if (model != null) {
            proc.environment().put("AGENTRT_URL", url);
            proc.environment().put("OPENAI_BASE_URL", model);
            proc.environment().put("OPENAI_API_KEY", "fixture");
        }
        return proc.start();
    }

    private void host(JdbcRecordStore store, ManagedProfileStore profiles) throws Exception {
        node = start("node", "tests/runtime/e2e/managed-host.mjs");
        var endpoints = DurableJson.parse(node.inputReader().readLine());
        url = endpoints.required("url").asText();
        model = endpoints.required("model").asText();
        var config =
                new MockEnvironment()
                        .withProperty("MANAGED_AGENTS_RUNTIME_URL", url)
                        .withProperty("MANAGED_AGENTS_RUNTIME_KEY", key)
                        .withProperty("MANAGED_AGENTS_RUNTIME_ADMISSION", admission);
        bridge = new RemoteSessions(store, profiles, control, config);
        sessions =
                new ManagedSessions(
                        bridge,
                        store,
                        profiles,
                        bridge,
                        mock(ManagedDefinitions.class),
                        control,
                        jwt,
                        new RecordObjectStore(store));
    }

    private void worker() throws Exception {
        if (List.of("typescript", "pi", "codex").contains(harness)) {
            worker = start("node", "workers/agent/dist/index.js");
            return;
        }
        worker =
                start(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-jar",
                        "workers/agent/" + harness + "/target/" + harness + "-worker-0.1.0.jar");
    }

    @AfterEach
    void stop() throws Exception {
        for (var process : new Process[] {worker, node})
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                assertTrue(process.waitFor(5, TimeUnit.SECONDS));
            }
    }

    private JsonNode request(String id, String op, Object payload) {
        headers.set("Idempotency-Key", id);
        String body = DurableJson.value(Map.of("operation", op, "payload", payload)).toString();
        return DurableJson.parse(
                new ManagedSessionController(sessions)
                        .request(SID, body, headers)
                        .block(Duration.ofSeconds(10)));
    }

    private static void until(Supplier<Boolean> done) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        while (!done.get()) {
            if (System.nanoTime() > end) fail("Runtime condition did not converge");
            Thread.sleep(100);
        }
    }

    @Test
    @Timeout(90)
    @EnabledIfEnvironmentVariable(named = "MANAGED_AGENTSCOPE_WORKER", matches = "true")
    void agentScopeWorkerResumesThroughSamePlatformContract() throws Exception {
        harness = "agentscope";
        oneAuthoritySurvivesRuntimeWorkerAndPlatformRestart();
    }

    @Test
    @Timeout(90)
    void piWorkerResumesThroughSamePlatformContract() throws Exception {
        harness = "pi";
        oneAuthoritySurvivesRuntimeWorkerAndPlatformRestart();
    }

    @Test
    @Timeout(90)
    void typescriptWorkerResumesThroughSamePlatformContract() throws Exception {
        harness = "typescript";
        oneAuthoritySurvivesRuntimeWorkerAndPlatformRestart();
    }

    @Test
    @Timeout(90)
    @EnabledIfEnvironmentVariable(named = "AGENTRT_CODEX_BIN", matches = ".+")
    void codexWorkerResumesThroughSamePlatformContract() throws Exception {
        harness = "codex";
        oneAuthoritySurvivesRuntimeWorkerAndPlatformRestart();
    }

    @Test
    void runtimeEndpointAndSigningKeyAreMandatory() {
        var env = new MockEnvironment();
        assertThrows(
                IllegalStateException.class, () -> new RemoteSessions(null, null, control, env));
        env.withProperty("MANAGED_AGENTS_RUNTIME_URL", "http://127.0.0.1:8100");
        assertThrows(
                IllegalStateException.class, () -> new RemoteSessions(null, null, control, env));
        env.withProperty("MANAGED_AGENTS_RUNTIME_KEY", "short");
        assertThrows(
                IllegalArgumentException.class, () -> new RemoteSessions(null, null, control, env));
        env.withProperty("MANAGED_AGENTS_RUNTIME_KEY", key)
                .withProperty("MANAGED_AGENTS_RUNTIME_HARNESSES", "typescript,pi");
        assertThrows(
                IllegalArgumentException.class, () -> new RemoteSessions(null, null, control, env));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        RemoteSessions.validatePublication(
                                DurableJson.value(Map.of("harnessVersion", "latest"))));
    }

    @Test
    @Timeout(90)
    void oneAuthoritySurvivesRuntimeWorkerAndPlatformRestart() throws Exception {
        try (var store = JdbcRecordStore.sqlite(dir.resolve("platform.db"))) {
            var profiles = new ManagedProfileStore(store, ManagedDurablePlatformTest.crypto());
            var template = ManagedDurablePlatformTest.profile(SID);
            ObjectNode modelBinding = (ObjectNode) template.model().deepCopy();
            if ("codex".equals(harness)) modelBinding.put("api", "openai-responses");
            ObjectNode resolved = (ObjectNode) template.resolved().deepCopy();
            resolved.put("personalExecution", "pi".equals(harness));
            ((ObjectNode) resolved.required("session")).put("agentId", "demo");
            ((ObjectNode) resolved.required("agentSnapshot"))
                    .put("harness", harness)
                    .putArray("skills")
                    .addObject()
                    .put("name", "review");
            resolved.putObject("definitionFiles")
                    .put("skills/review/SKILL.md", "review-skill-v1")
                    .put("skills/disabled/SKILL.md", "not visible");
            var tools =
                    Map.of(
                            "memory",
                            new ManagedProfile.Tool(
                                    ManagedProfile.Kind.MEMORY,
                                    DurableJson.value(
                                            Map.of(
                                                    "name",
                                                    "memory",
                                                    "description",
                                                    "Read notes",
                                                    "parameters",
                                                    Map.of("type", "object"))),
                                    DurableJson.value(
                                            Map.of("mounts", List.of(Map.of("storeId", "notes")))),
                                    ManagedProfile.Permission.ASK));
            var spec =
                    ManagedProfile.specification(
                            template.session().key(),
                            ManagedProfile.version(resolved, modelBinding, tools),
                            "1");
            var profile =
                    new ManagedProfile(
                            spec, "tenant", "default", "owner", resolved, modelBinding, tools);
            var policy = (ObjectNode) ManagedDurablePlatformTest.policy();
            policy.put("execution_until", System.currentTimeMillis() + 600000);
            profiles.admit(profile, policy);
            headers.setBearerAuth(jwt.generate("owner", "owner", List.of()));
            host(store, profiles);
            boolean draining = !"pi".equals(harness);
            if (draining) {
                assertThrows(IllegalArgumentException.class, () -> bridge.bind(profile));
                // An immutable binding saved before the managed engine cutover.
                store.transaction(
                        profile.session().key().storageKey(),
                        tx -> {
                            tx.put(
                                    "platform:runtime-binding",
                                    DurableJson.value(
                                            Map.of(
                                                    "harness",
                                                    harness,
                                                    "hands",
                                                    "managed-tools",
                                                    "resources",
                                                    RuntimeDefinition.manifest(profile)
                                                            .put("harness", harness))));
                            return null;
                        });
            }
            var actor =
                    DurableJson.value(Map.of("user", "owner", "key_hash", "", "internal", false));
            var initial =
                    DurableJson.value(
                            sessions.provision(
                                    "tenant",
                                    "default",
                                    SID,
                                    resolved,
                                    policy,
                                    actor,
                                    DurableJson.value(Map.of("agentVersion", 1))));
            assertEquals("agentrt.v1", initial.path("executionEngine").asText());
            assertEquals(harness, initial.at("/executionResources/harness").asText());
            if (draining) {
                assertTrue(initial.at("/executionResources/harnessVersion").isMissingNode());
            } else {
                assertEquals("1.10.0", initial.at("/executionResources/harnessVersion").asText());
            }
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            RuntimeDefinition.checkModel(
                                    profile, "codex".equals(harness) ? "pi" : "codex"));
            assertEquals(1, initial.at("/executionResources/skills").size());
            assertEquals(1, initial.at("/executionResources/files").size());
            assertThrows(
                    SecurityException.class,
                    () -> RuntimeDefinition.read(profile, "skills/disabled/SKILL.md"));
            assertThrows(
                    SecurityException.class, () -> RuntimeDefinition.read(profile, "../SKILL.md"));
            assertEquals(
                    "review-skill-v1",
                    RuntimeDefinition.read(profile, "skills/review/SKILL.md")
                            .required("content")
                            .asText());
            var sessionKey = profile.session().key();
            var capabilities =
                    request("capabilities", "capabilities", Map.of()).required("commands");
            for (String command : List.of("exportContext", "importContext", "placement"))
                assertTrue(capabilities.toString().contains("\"" + command + "\""));
            assertEquals(
                    "pi".equals(harness), capabilities.toString().contains("configurePlacement"));
            var wrongUser = ((ObjectNode) actor.deepCopy()).put("user", "outsider");
            assertThrows(
                    SecurityException.class,
                    () -> sessions.request(sessionKey, wrongUser, "snapshot", actor, "read"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> request("bad", "submit", Map.of("input", "invalid", "maxModelCalls", 0)));
            assertEquals(
                    "Renamed",
                    request("rename", "metadata", Map.of("title", "Renamed"))
                            .at("/metadata/title")
                            .asText());
            var input =
                    Map.of(
                            "input",
                            Map.of(
                                    "schemaVersion",
                                    "1",
                                    "content",
                                    List.of(Map.of("type", "text", "text", "Summarize my notes"))));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            request(
                                    "non-text",
                                    "submit",
                                    Map.of(
                                            "input",
                                            Map.of("content", List.of(Map.of("type", "image"))))));
            if (draining) {
                // The old deployment reserved r1 but crashed before sending it to the Runtime.
                var payload = DurableJson.value(input);
                var run = DurableJson.hash(List.of(sessionKey, "r1"));
                var caller = sessions.actor(sessionKey, headers);
                var entry =
                        DurableJson.value(
                                new TurnAdmissions.Admission(
                                        "r1",
                                        RemoteSessions.textInput(payload.required("input")),
                                        caller,
                                        "owner",
                                        100));
                store.transaction(
                        ManagedTasks.scope(sessionKey),
                        tx -> {
                            tx.put(
                                    TurnAdmissions.commandPart("r1"),
                                    DurableJson.value(
                                            Map.of(
                                                    "digest",
                                                    DurableJson.hash(
                                                            List.of("submit", payload, caller)),
                                                    "operation",
                                                    "submit")));
                            tx.put(TurnAdmissions.RUN + run, entry);
                            ManagedAccess.grant(tx, run, policy, entry);
                            return null;
                        });
            }
            var turn = request("r1", "submit", input).required("runId").asText();
            assertEquals(turn, request("r1", "submit", input).path("runId").asText());
            assertThrows(
                    DurableException.class,
                    () -> request("r1", "submit", Map.of("input", "different")));
            worker();
            until(
                    () ->
                            request("snap", "snapshot", Map.of())
                                            .at("/projection/interactions")
                                            .size()
                                    == 1);
            String approval =
                    request("snap", "snapshot", Map.of())
                            .at("/projection/interactions")
                            .fieldNames()
                            .next();
            if (draining) {
                var conflict =
                        assertThrows(DurableException.class, () -> request("new", "submit", input));
                assertEquals(DurableException.Code.CONFLICT, conflict.code());
            }
            stop();
            assertThrows(DurableException.class, () -> request("r2", "submit", input));
            admission = "drain";
            host(store, profiles);
            var blocked =
                    assertThrows(DurableException.class, () -> bridge.checkNewSession(profile));
            assertEquals(DurableException.Code.UNAVAILABLE, blocked.code());
            assertEquals(turn, request("r1", "submit", input).path("runId").asText());
            var rejected =
                    assertThrows(DurableException.class, () -> request("fresh", "submit", input));
            assertEquals(
                    draining ? DurableException.Code.CONFLICT : DurableException.Code.UNAVAILABLE,
                    rejected.code());
            assertEquals(
                    turn,
                    request("read", "receipt", Map.of("requestId", "r1"))
                            .at("/result/runId")
                            .asText());
            var event =
                    new ManagedSessionController(sessions)
                            .stream(SID, initial.at("/snapshot/cursor").asText(), null, headers)
                                    .next()
                                    .block(Duration.ofSeconds(5));
            assertNotNull(event);
            assertEquals(SID, DurableJson.parse(event.data()).at("/session/sessionId").asText());
            request(
                    "answer",
                    "respond",
                    Map.of("runId", turn, "interactionId", approval, "response", true));
            var saved = new AtomicBoolean(false);
            when(control.memory(eq("owner"), eq(""), any()))
                    .thenAnswer(
                            i -> {
                                var inputArg = (JsonNode) i.getArgument(2);
                                if (inputArg.required("action").asText().equals("start")) {
                                    assertTrue(saved.compareAndSet(false, true));
                                    throw new DurableException(
                                            DurableException.Code.UNAVAILABLE, "receipt lost");
                                }
                                return saved.get()
                                        ? DurableJson.value(
                                                Map.of(
                                                        "state",
                                                        "SUCCEEDED",
                                                        "result",
                                                        "remembered"))
                                        : DurableJson.value(Map.of("state", "NOT_FOUND"));
                            });
            var live =
                    "spring-ai".equals(harness)
                            ? new ManagedSessionController(sessions)
                                    .stream(
                                                    SID,
                                                    initial.at("/snapshot/cursor").asText(),
                                                    "MESSAGE,THINKING",
                                                    headers)
                                            .filter(e -> "message.delta".equals(e.event()))
                                            .next()
                                            .timeout(Duration.ofSeconds(20))
                                            .toFuture()
                            : null;
            worker();
            until(
                    () -> {
                        bridge.tick();
                        return request("run", "run", Map.of("runId", turn))
                                .path("status")
                                .asText()
                                .equals("SUCCEEDED");
                    });
            if (live != null) {
                var preview = live.get();
                assertTrue(preview.id() == null);
                var frame = DurableJson.parse(preview.data());
                assertEquals(turn, frame.path("turnId").asText());
                assertFalse(frame.at("/data/text").asText().isEmpty());
                assertFalse(frame.has("cursor"));
            }
            var snapshot = request("s", "snapshot", Map.of());
            assertEquals(1, snapshot.required("runs").size());
            var message = snapshot.at("/runs/0/inputMessageId").asText();
            assertFalse(message.isBlank());
            assertFalse(message.equals(turn));
            var record = snapshot.at("/projection/messages").required(message);
            assertEquals("Summarize my notes", record.path("text").asText());
            assertEquals("user", record.at("/message/role").asText());
            assertEquals(turn, record.path("turnId").asText());
            assertTrue(snapshot.at("/projection/threads/main/observable").isObject());
            assertTrue(
                    request("jobs", "jobs", Map.of("parentId", turn)).required("items").isEmpty());
            var trace = request("export", "evaluation", Map.of("runId", turn));
            assertEquals("Summarize my notes", trace.required("input").asText());
            assertTrue(trace.required("expectedOutput").asText().contains("remembered"));
            assertFalse(trace.required("operations").isEmpty());
            assertFalse(trace.toString().contains("private prompt"));
            assertThrows(
                    SecurityException.class,
                    () ->
                            sessions.request(
                                    sessionKey,
                                    wrongUser,
                                    "evaluation",
                                    DurableJson.value(Map.of("runId", turn)),
                                    "export"));
            assertFalse(
                    request("usage", "usage", Map.of("runId", turn))
                            .path("modelCalls")
                            .isMissingNode());
            assertTrue(snapshot.at("/runs/0/output").toString().contains("remembered"));
            var page = request("history", "history", Map.of("limit", 1));
            assertEquals("user", page.at("/items/0/role").asText());
            assertEquals("Summarize my notes", page.at("/items/0/text").asText());
            assertEquals(turn, page.at("/items/0/turnId").asText());
            var remainder =
                    request("more", "history", Map.of("cursor", page.required("cursor").asText()));
            var messages = remainder.required("items");
            assertEquals("assistant", messages.get(messages.size() - 1).required("role").asText());
            assertFalse(remainder.has("events"));
            var points = request("points", "checkpoints", Map.of());
            assertEquals(1, points.size());
            assertEquals(turn, points.get(0).required("turnId").asText());
            long first = points.get(0).required("position").asLong();
            var restore = Map.of("position", first, "expectedPosition", first);
            var installed = request("install", "restore", restore);
            assertTrue(installed.required("position").asLong() > first);
            assertEquals(installed, request("install", "restore", restore));
            assertThrows(DurableException.class, () -> request("stale", "restore", restore));
            assertTrue(saved.get());
            assertEquals(turn, sessions.turns(sessionKey).get(0).turnId());
            if (!draining) {
                stop();
                admission = "active";
                host(store, profiles);
                bridge.checkNewSession(profile);
                assertEquals(turn, request("r1", "submit", input).path("runId").asText());
                assertNotNull(request("fresh", "submit", input).required("runId"));
            }
        }
    }
}
