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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.Executor;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;
import io.agentscope.durable.store.RecordObjectStore;
import io.agentscope.durable.worker.TransactionalExecutionStore;
import io.agentscope.durable.worker.WorkerRuntime;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.agentservice.execution.agentscope.AgentScopeHarness;
import io.ma.managed.server.agentservice.execution.agentscope.ManagedAdmissions;
import io.ma.managed.server.durable.ManagedAccess;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import io.ma.managed.server.web.managed.service.VaultCrypto;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.publisher.Flux;

class ManagedDurablePlatformTest extends ManagedUserApiTestBase {
    @TempDir Path directory;
    static final JsonNode ACTOR =
            DurableJson.value(Map.of("user", "owner", "key_hash", "", "internal", false));

    static JsonNode policy() {
        return DurableJson.value(
                Map.of(
                        "tenant",
                        "tenant",
                        "namespace",
                        "default",
                        "scope_id",
                        "a".repeat(64),
                        "enabled",
                        true,
                        "valid_until",
                        System.currentTimeMillis() + 120000,
                        "humans",
                        Map.of(
                                "owner",
                                List.of("read", "invoke", "approve", "cancel", "interact"))));
    }

    static ManagedProfile profile(String id) {
        var resolved =
                DurableJson.value(
                        Map.of(
                                "session",
                                Map.of("ownerId", "owner"),
                                "agentSnapshot",
                                Map.of(
                                        "name",
                                        "managed-test",
                                        "model",
                                        "fixture",
                                        "system",
                                        "private prompt",
                                        "maxIters",
                                        5)));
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
                                "MANAGED_MODEL_FIXTURE"));
        var schema =
                DurableJson.value(
                        Map.of(
                                "name",
                                "remote_echo",
                                "description",
                                "Echo remotely",
                                "parameters",
                                Map.of("type", "object", "properties", Map.of())));
        var tools =
                Map.of(
                        "remote_echo",
                        new ManagedProfile.Tool(
                                ManagedProfile.Kind.SANDBOX,
                                schema,
                                DurableJson.value(
                                        Map.of("kind", "sandbox", "operation", "sandbox.exec")),
                                ManagedProfile.Permission.ALLOW));
        var definition =
                ManagedProfile.specification(
                        ManagedProfile.key("tenant", "default", id),
                        ManagedProfile.version(resolved, model, tools),
                        AgentScopeCheckpointCodec.STATE_VERSION);
        return new ManagedProfile(definition, "tenant", "default", "owner", resolved, model, tools);
    }

    static VaultCrypto crypto() {
        return new VaultCrypto(new MockEnvironment(), "fixture-secret-that-is-long-enough");
    }

    static Model model(AtomicInteger calls) {
        return new Model() {
            public String getModelName() {
                return "fixture";
            }

            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                if (tools == null
                        || tools.stream().noneMatch(tool -> "remote_echo".equals(tool.getName()))) {
                    return Flux.just(
                            ChatResponse.builder()
                                    .content(List.of(TextBlock.builder().text("NO_REPLY").build()))
                                    .build());
                }
                calls.incrementAndGet();
                boolean applied =
                        messages.stream()
                                .flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                                .anyMatch(r -> !r.isSuspended());
                return Flux.just(
                        ChatResponse.builder()
                                .content(
                                        applied
                                                ? List.of(
                                                        TextBlock.builder()
                                                                .text("Recovered tool result")
                                                                .build())
                                                : List.of(
                                                        ToolUseBlock.builder()
                                                                .id("remote-call")
                                                                .name("remote_echo")
                                                                .input(Map.of())
                                                                .build()))
                                .build());
            }
        };
    }

    @Test
    void embeddedAgentRecoversWithSeparateWorkerWithoutRepeatingACompletedTool() throws Exception {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("platform.db"))) {
            SessionBackend backend =
                    new TransactionalSessionBackend(
                            records, new RecordObjectStore(records), ManagedAdmissions.policy());
            var profiles = new ManagedProfileStore(records, crypto());
            var profile = profile("native-" + directory.getFileName());
            var key = profile.session().key();
            profiles.admit(profile, policy());
            var starts = new AtomicInteger();
            var calls = new AtomicInteger();
            Executor provider =
                    new Executor() {
                        public Capabilities capabilities() {
                            return new Capabilities(false, false, false);
                        }

                        public ExecutionResult startExecution(ExecutionRequest request) {
                            starts.incrementAndGet();
                            return new ExecutionResult(
                                    ExecutionState.SUCCEEDED,
                                    "provider-1",
                                    DurableJson.value("echo"),
                                    null);
                        }

                        public ExecutionResult cancel(ExecutionRequest request, String handle) {
                            throw new AssertionError("No cancellation expected");
                        }

                        public ExecutionResult query(ExecutionRequest request, String handle) {
                            throw new AssertionError("Completed tool must use Worker receipt");
                        }
                    };
            try (var worker =
                            new WorkerRuntime(
                                    new TransactionalExecutionStore(records, "hands"),
                                    Map.of("hands", provider));
                    var server =
                            new DurablePlatformServer(
                                    new InetSocketAddress("127.0.0.1", 0),
                                    profiles,
                                    mock(TurnAdmissions.class),
                                    mock(ManagedControlPlane.class),
                                    profiles::policy,
                                    "hands-secret",
                                    4)) {
                server.start();
                String runId;
                try (var first =
                        AgentScopeHarness.runtime(
                                backend,
                                profiles,
                                ignored -> model(calls),
                                worker.localExecutor(),
                                provider,
                                1,
                                LiveEvents.local())) {
                    first.createSession(key, profile.binding().harness());
                    var admissions = new ManagedAdmissions(records, first, profiles);
                    runId =
                            admissions
                                    .submit(
                                            key,
                                            "user-1",
                                            DurableJson.value("Call remote echo"),
                                            ACTOR,
                                            10)
                                    .runId();
                    var capabilities =
                            first.capabilities(
                                    backend.thread(new ThreadKey(key, "main")).definition());
                    DurableProtocol.validate("definitionCapabilities", capabilities);
                    assertEquals(
                            HarnessAdapter.RecoveryBoundary.TOOL_BOUNDARY,
                            capabilities.harness().recoveryBoundary());
                    assertEquals(
                            List.of(ManagedProfile.HARNESS),
                            first.executionCapabilities().resolvedHarnesses());
                    assertEquals(0, calls.get());
                    first.tick(new ThreadKey(key, "main"));
                    assertEquals(1, calls.get());
                    for (int attempt = 0; attempt < 30 && starts.get() == 0; attempt++) {
                        Thread.sleep(100);
                        first.tick(new ThreadKey(key, "main"));
                        worker.tick();
                    }
                }
                assertEquals(
                        1, starts.get(), () -> backend.events(key, null, 100).events().toString());
                try (var recovered =
                        AgentScopeHarness.runtime(
                                backend,
                                profiles,
                                ignored -> model(calls),
                                worker.localExecutor(),
                                provider,
                                1,
                                LiveEvents.local())) {
                    for (int i = 0;
                            i < 10
                                    && !backend.turn(new ThreadKey(key, "main"), runId)
                                            .status()
                                            .terminal();
                            i++) {
                        Thread.sleep(130);
                        recovered.tick(new ThreadKey(key, "main"));
                    }
                    assertEquals(
                            TurnStatus.SUCCEEDED,
                            backend.turn(new ThreadKey(key, "main"), runId).status(),
                            () ->
                                    String.valueOf(
                                            recovered.lastFailure(new ThreadKey(key, "main"))));
                    assertEquals(2, calls.get());
                    assertEquals(1, starts.get());
                    assertFalse(backend.snapshot(key).toString().contains("private prompt"));
                    assertEquals(
                            3,
                            records.<Integer>transaction(
                                    ManagedProfileStore.primaryThread(key).storageKey(),
                                    tx -> tx.get("platform:budget:" + runId).asInt()));
                }
                var denied =
                        HttpClient.newHttpClient()
                                .send(
                                        HttpRequest.newBuilder(
                                                        URI.create(
                                                                "http://127.0.0.1:"
                                                                        + server.port()
                                                                        + "/internal/durable/backend"))
                                                .header(ManagedRuntimeClient.TOKEN, "hands-secret")
                                                .POST(
                                                        HttpRequest.BodyPublishers.ofString(
                                                                DurableProtocol.request(
                                                                                DurableProtocol
                                                                                        .Endpoint
                                                                                        .BACKEND,
                                                                                "capabilities",
                                                                                Map.of())
                                                                        .toString()))
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString());
                assertEquals(404, denied.statusCode());
                var removedExecutor =
                        HttpClient.newHttpClient()
                                .send(
                                        HttpRequest.newBuilder(
                                                        URI.create(
                                                                "http://127.0.0.1:"
                                                                        + server.port()
                                                                        + "/internal/durable/executor"))
                                                .header(ManagedRuntimeClient.TOKEN, "hands-secret")
                                                .POST(
                                                        HttpRequest.BodyPublishers.ofString(
                                                                DurableProtocol.request(
                                                                                DurableProtocol
                                                                                        .Endpoint
                                                                                        .EXECUTOR,
                                                                                "capabilities",
                                                                                Map.of())
                                                                        .toString()))
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString());
                assertEquals(404, removedExecutor.statusCode());
            }
        }
    }

    @Test
    void handsCredentialsAreBoundToFrozenMountAndDoNotRequireTopLevelExecutionId()
            throws Exception {
        var original = profile("credentials");
        var resolved = DurableJson.value(Map.of("session", Map.of("vaultIds", List.of("vault-1"))));
        var tool =
                new ManagedProfile.Tool(
                        ManagedProfile.Kind.MCP,
                        DurableJson.value(
                                Map.of(
                                        "name",
                                        "tools__echo",
                                        "parameters",
                                        Map.of("type", "object"))),
                        DurableJson.value(
                                Map.of(
                                        "tool",
                                        "echo",
                                        "server",
                                        Map.of(
                                                "name",
                                                "tools",
                                                "url",
                                                "https://tools.example/mcp"))),
                        ManagedProfile.Permission.ALLOW);
        var profile =
                new ManagedProfile(
                        ManagedProfile.specification(
                                original.session().key(),
                                ManagedProfile.version(
                                        resolved, original.model(), Map.of("tools__echo", tool)),
                                AgentScopeCheckpointCodec.STATE_VERSION),
                        original.tenant(),
                        original.namespace(),
                        original.owner(),
                        resolved,
                        original.model(),
                        Map.of("tools__echo", tool));
        var profiles = mock(ManagedProfileStore.class);
        when(profiles.get(profile.session().key())).thenReturn(profile);
        var control = mock(ManagedControlPlane.class);
        when(control.credentials(profile.owner(), resolved.at("/session/vaultIds")))
                .thenReturn(
                        DurableJson.value(
                                List.of(
                                        Map.of(
                                                "type",
                                                "static_bearer",
                                                "target",
                                                "tools",
                                                "secret",
                                                "rotated"))));
        var admissions = mock(TurnAdmissions.class);
        try (var server =
                new DurablePlatformServer(
                        new InetSocketAddress("127.0.0.1", 0),
                        profiles,
                        admissions,
                        control,
                        profiles::policy,
                        "hands-secret",
                        2)) {
            server.start();
            var uri = URI.create("http://127.0.0.1:" + server.port() + "/internal/durable/");
            var hands = new ManagedRuntimeClient(uri, "hands-secret");
            var payload = Map.of("session", profile.session().key(), "tool", "tools__echo");
            assertEquals(
                    "Bearer rotated",
                    hands.call("mcp", payload).at("/headers/Authorization").asText());
            // A durable batch leaf has its own ID; credentials don't confer execution authority.
            verifyNoInteractions(admissions);
            assertThrows(
                    RuntimeException.class,
                    () -> new ManagedRuntimeClient(uri, "brain-secret").call("mcp", payload));
            assertThrows(
                    RuntimeException.class,
                    () ->
                            hands.call(
                                    "mcp",
                                    Map.of(
                                            "session",
                                            profile.session().key(),
                                            "tool",
                                            "arbitrary")));
        }
    }

    @Test
    void platformAdmissionAndTurnAreAtomicAndReplayTheOriginalCaller() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("admission.db"))) {
            var backend =
                    new TransactionalSessionBackend(
                            records, new RecordObjectStore(records), ManagedAdmissions.policy());
            var profiles = new ManagedProfileStore(records, crypto());
            var userRuntime = userRuntime(backend, profiles);
            var profile = profile("atomic-admission");
            var key = profile.session().key();
            var thread = ManagedProfileStore.primaryThread(key);
            profiles.admit(profile, policy());
            userRuntime.createSession(key, profile.binding().harness());
            var admissions = new ManagedAdmissions(records, userRuntime, profiles);
            var payload = DurableJson.value(Map.of("input", "input", "maxModelCalls", 1));
            records.transaction(
                    thread.storageKey(),
                    tx -> {
                        tx.put("platform:lifecycle", DurableJson.value("archived"));
                        return null;
                    });
            assertThrows(
                    SecurityException.class,
                    () -> admissions.submitCommand(profile, "request", payload, ACTOR, null));
            assertTrue(backend.admission(thread, "request").isEmpty());
            assertNull(
                    records.snapshot(
                            thread.storageKey(),
                            tx -> tx.get(TurnAdmissions.commandPart("request"))));
            records.transaction(
                    thread.storageKey(),
                    tx -> {
                        tx.put("platform:lifecycle", DurableJson.value("active"));
                        return null;
                    });
            var accepted = admissions.submitCommand(profile, "request", payload, ACTOR, null);
            assertEquals(
                    accepted, admissions.submitCommand(profile, "request", payload, ACTOR, null));
            assertEquals(
                    accepted.runId(), backend.admission(thread, "request").orElseThrow().turnId());
            assertEquals(
                    ACTOR,
                    records.snapshot(
                            thread.storageKey(),
                            tx ->
                                    tx.get(ManagedAdmissions.RUN + accepted.runId())
                                            .required("actor")));
            var command =
                    records.snapshot(
                            thread.storageKey(),
                            tx -> tx.get(TurnAdmissions.commandPart("request")));
            assertEquals(accepted.runId(), command.required("result").required("runId").asText());
            assertNull(
                    records.snapshot(
                            key.storageKey(), tx -> tx.get(TurnAdmissions.commandPart("request"))));
            var changed = DurableJson.value(Map.of("input", "input", "maxModelCalls", 2));
            assertThrows(
                    DurableException.class,
                    () -> admissions.submitCommand(profile, "request", changed, ACTOR, null));
            records.transaction(
                    thread.storageKey(),
                    tx -> {
                        tx.put(
                                TurnAdmissions.commandPart("other"),
                                DurableJson.value(Map.of("digest", "other-command")));
                        return null;
                    });
            assertThrows(
                    DurableException.class,
                    () -> admissions.submitCommand(profile, "other", payload, ACTOR, null));
            assertTrue(backend.admission(thread, "other").isEmpty());
            assertEquals(1, backend.snapshot(thread).turns().size());
        }
    }

    @Test
    void expiredPublicSubmissionRefreshesAfterRollbackAndRechecksCurrentPolicy() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("expired-admission.db"))) {
            var backend =
                    new TransactionalSessionBackend(
                            records, new RecordObjectStore(records), ManagedAdmissions.policy());
            var profiles = new ManagedProfileStore(records, crypto());
            var runtime = userRuntime(backend, profiles);
            var profile = profile("expired-admission");
            var key = profile.session().key();
            var thread = ManagedProfileStore.primaryThread(key);
            var stale = policy().deepCopy();
            ((ObjectNode) stale).put("valid_until", 1);
            profiles.admit(profile, stale);
            runtime.createSession(key, profile.binding().harness());
            var admissions = new ManagedAdmissions(records, runtime, profiles);
            var payload = DurableJson.value(Map.of("input", "input", "maxModelCalls", 1));
            var denied = policy().deepCopy();
            ((ObjectNode) denied).put("enabled", false);

            assertThrows(
                    SecurityException.class,
                    () ->
                            admissions.submitCommand(
                                    profile,
                                    "request",
                                    payload,
                                    ACTOR,
                                    session -> {
                                        assertEquals(key, session);
                                        assertTrue(backend.admission(thread, "request").isEmpty());
                                        profiles.policy(key, DurableJson.hash(stale), denied);
                                    }));
            assertTrue(backend.admission(thread, "request").isEmpty());
            profiles.policy(key, DurableJson.hash(denied), policy());
            var accepted = admissions.submitCommand(profile, "request", payload, ACTOR, null);
            assertEquals(
                    accepted.runId(), backend.admission(thread, "request").orElseThrow().turnId());
        }
    }

    @Test
    void grantCannotBeForgedAndRevocationDoesNotRewriteAnAdmittedEffect() {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("grants.db"))) {
            var backend =
                    new TransactionalSessionBackend(
                            records, new RecordObjectStore(records), ManagedAdmissions.policy());
            var profiles = new ManagedProfileStore(records, crypto());
            var userRuntime = userRuntime(backend, profiles);
            var profile = profile("grants");
            var key = profile.session().key();
            profiles.admit(profile, policy());
            userRuntime.createSession(profile.session().key(), profile.binding().harness());
            var admissions = new ManagedAdmissions(records, userRuntime, profiles);
            var run = admissions.submit(key, "r", DurableJson.value("input"), ACTOR, 5);
            var lease =
                    backend.claim(new ThreadKey(key, "main"), "owner", Duration.ofSeconds(30))
                            .orElseThrow();
            var frame = backend.frame(lease);
            var call =
                    profile.binding("remote_echo", "hands").call("c", DurableJson.value(Map.of()));
            backend.commit(
                    lease,
                    new Commit(
                            "intent",
                            frame.turn().revision(),
                            frame.checkpoint(),
                            List.of(call),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.RUNNING,
                            null,
                            null,
                            null));
            String id =
                    TransactionalSessionBackend.executionId(
                            new ThreadKey(key, "main"), run.runId(), "c");
            var request = backend.execution(new ThreadKey(key, "main"), id).request();
            assertThrows(SecurityException.class, () -> admissions.authorizeExecution(request));
            backend.beginDispatch(lease, id);
            admissions.authorizeExecution(request);
            var stale = ((ObjectNode) policy()).put("valid_until", 1);
            var disabled = ((ObjectNode) policy()).put("enabled", false);
            profiles.policy(key, DurableJson.hash(profiles.policy(key)), stale);
            var refreshes = new AtomicInteger();
            admissions.authorizeStart(
                    request,
                    session -> {
                        assertEquals(key, session);
                        refreshes.incrementAndGet();
                        profiles.policy(session, DurableJson.hash(stale), policy());
                    });
            assertEquals(1, refreshes.get());
            profiles.policy(key, DurableJson.hash(profiles.policy(key)), stale);
            assertThrows(
                    SecurityException.class,
                    () ->
                            admissions.authorizeStart(
                                    request,
                                    session ->
                                            profiles.policy(
                                                    session, DurableJson.hash(stale), disabled)));
            profiles.policy(
                    key,
                    DurableJson.hash(profiles.policy(key)),
                    DurableJson.value(Map.of("enabled", false)));
            admissions.authorizeExecution(request);
            assertThrows(
                    SecurityException.class,
                    () ->
                            admissions.authorizeExecution(
                                    new ExecutionRequest(
                                            id,
                                            new ThreadKey(key, "main"),
                                            run.runId(),
                                            new ToolCall(
                                                    "c",
                                                    "platform",
                                                    "remote_echo",
                                                    DurableJson.value(Map.of("forged", true))))));
            assertThrows(
                    SecurityException.class,
                    () -> admissions.submit(key, "new", DurableJson.value("input"), ACTOR, 5));
            assertThrows(
                    SecurityException.class,
                    () ->
                            ManagedAccess.authorize(
                                    "owner",
                                    DurableJson.value(
                                            Map.of(
                                                    "user",
                                                    "owner",
                                                    "key_hash",
                                                    "",
                                                    "internal",
                                                    true)),
                                    policy(),
                                    "invoke",
                                    System.currentTimeMillis()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void executionSurvivesExpiredAccessButNotPushedRevocation(boolean revoked) {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("permit.db"))) {
            var profiles = new ManagedProfileStore(records, crypto());
            var backend =
                    new TransactionalSessionBackend(
                            records,
                            new RecordObjectStore(records),
                            ManagedAdmissions.policy(
                                    key -> {
                                        throw new AssertionError(
                                                "Control Plane called during execution");
                                    }));
            var runtime = userRuntime(backend, profiles);
            var profile = profile("permit");
            var key = profile.session().key();
            var live =
                    ((ObjectNode) policy())
                            .put("issued_at", 1)
                            .put("execution_until", System.currentTimeMillis() + 90000);
            profiles.admit(profile, live);
            runtime.createSession(key, profile.binding().harness());
            var admissions = new ManagedAdmissions(records, runtime, profiles);
            admissions.submit(key, "start", DurableJson.value("input"), ACTOR, 5);
            var thread = ManagedProfileStore.primaryThread(key);
            var lease = backend.claim(thread, "worker", Duration.ofSeconds(30)).orElseThrow();
            var frame = backend.frame(lease);
            var directory = new PlatformDirectory(records);
            var expired =
                    live.deepCopy()
                            .put("kind", "policy")
                            .put("valid_until", 1)
                            .put("issued_at", 3)
                            .put("enabled", !revoked);
            directory.apply(DurableJson.value(List.of(Map.of("payload", expired))));
            directory.apply(
                    DurableJson.value(
                            List.of(
                                    Map.of(
                                            "payload",
                                            live.deepCopy()
                                                    .put("kind", "policy")
                                                    .put("issued_at", 2)))));
            assertEquals(1, profiles.policy(key).path("valid_until").asLong());
            assertThrows(
                    RuntimeException.class,
                    () -> admissions.submit(key, "new", DurableJson.value("new"), ACTOR, 5));
            var command =
                    new Commit(
                            "intent",
                            frame.turn().revision(),
                            frame.checkpoint(),
                            List.of(
                                    profile.binding("remote_echo", "hands")
                                            .call("tool", DurableJson.value(Map.of()))),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.RUNNING,
                            null,
                            null,
                            null);
            if (revoked)
                assertThrows(SecurityException.class, () -> backend.commit(lease, command));
            else {
                var receipt = backend.commit(lease, command);
                assertEquals(receipt, backend.commit(lease, command));
                assertEquals(1, backend.frame(lease).tools().size());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void expiredPolicyIsRefreshedBeforeTheSameProtectedCommit(boolean allowed) {
        try (var records = JdbcRecordStore.sqlite(directory.resolve("refresh.db"))) {
            var profiles = new ManagedProfileStore(records, crypto());
            var refreshes = new AtomicInteger();
            var backend =
                    new TransactionalSessionBackend(
                            records,
                            new RecordObjectStore(records),
                            ManagedAdmissions.policy(
                                    session -> {
                                        refreshes.incrementAndGet();
                                        var updated =
                                                ((ObjectNode) policy()).put("enabled", allowed);
                                        profiles.policy(
                                                session,
                                                DurableJson.hash(profiles.policy(session)),
                                                updated);
                                    }));
            var runtime = userRuntime(backend, profiles);
            var profile = profile("policy-refresh");
            var key = profile.session().key();
            profiles.admit(profile, policy());
            runtime.createSession(key, profile.binding().harness());
            new ManagedAdmissions(records, runtime, profiles)
                    .submit(key, "request", DurableJson.value("input"), ACTOR, 5);
            var thread = ManagedProfileStore.primaryThread(key);
            var lease = backend.claim(thread, "brain", Duration.ofSeconds(30)).orElseThrow();
            var frame = backend.frame(lease);
            profiles.policy(
                    key,
                    DurableJson.hash(profiles.policy(key)),
                    ((ObjectNode) policy()).put("valid_until", 1));
            var command =
                    new Commit(
                            "intent",
                            frame.turn().revision(),
                            frame.checkpoint(),
                            List.of(
                                    profile.binding("remote_echo", "hands")
                                            .call("tool", DurableJson.value(Map.of()))),
                            List.of(),
                            List.of(),
                            List.of(),
                            TurnStatus.RUNNING,
                            null,
                            null,
                            null);
            if (allowed) {
                var receipt = backend.commit(lease, command);
                assertEquals(receipt, backend.commit(lease, command));
                assertEquals(1, backend.frame(lease).tools().size());
            } else {
                assertThrows(SecurityException.class, () -> backend.commit(lease, command));
                assertTrue(backend.frame(lease).tools().isEmpty());
            }
            assertEquals(1, refreshes.get());
        }
    }
}
