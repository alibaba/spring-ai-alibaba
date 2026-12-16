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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.OutputPage;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.Executor;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedHandsExecutorsTest {
    @TempDir Path directory;

    @Test
    void invalidMcpArgumentsDoNotAcquireAConnectionLease() {
        var template = ManagedSandboxesTest.profile("mcp");
        var tool =
                new ManagedProfile.Tool(
                        ManagedProfile.Kind.MCP,
                        DurableJson.value(
                                Map.of("name", "remote", "parameters", Map.of("type", "object"))),
                        DurableJson.value(
                                Map.of(
                                        "tool",
                                        "work",
                                        "server",
                                        Map.of("name", "server"),
                                        "descriptor",
                                        Map.of(
                                                "name",
                                                "work",
                                                "inputSchema",
                                                Map.of("type", "object")))),
                        ManagedProfile.Permission.ALLOW);
        var tools = Map.of("remote", tool);
        var profile =
                new ManagedProfile(
                        ManagedProfile.specification(
                                template.session().key(),
                                ManagedProfile.version(
                                        template.resolved(), template.model(), tools),
                                "fixture-v1"),
                        template.tenant(),
                        template.namespace(),
                        template.owner(),
                        template.resolved(),
                        template.model(),
                        tools);
        var platform = mock(ManagedRuntimeClient.class);
        when(platform.profile(profile.session().key())).thenReturn(profile);
        var mcp = mock(ManagedMcpClients.class);
        var request =
                new ExecutionRequest(
                        "invalid",
                        new ThreadKey(profile.session().key(), "main"),
                        "run",
                        profile.binding("remote", "hands")
                                .call("call", DurableJson.value(List.of())));
        try (var records = JdbcRecordStore.sqlite(directory.resolve("mcp.db"));
                var hands =
                        new ManagedHandsExecutors(
                                records,
                                platform,
                                (p, b) -> {
                                    throw new AssertionError();
                                },
                                mcp,
                                null,
                                2,
                                1,
                                2,
                                error -> fail(error))) {
            var executor = hands.resolve(request);
            assertThrows(IllegalArgumentException.class, () -> executor.validateStart(request));
            verifyNoInteractions(mcp);
        }
    }

    @Test
    void frozenBindingAndPreflightReachTheProvider() {
        var profile = ManagedSandboxesTest.profile("preflight");
        var platform = mock(ManagedRuntimeClient.class);
        when(platform.profile(profile.session().key())).thenReturn(profile);
        var provider = mock(Executor.class);
        var request =
                new ExecutionRequest(
                        "execution",
                        new ThreadKey(profile.session().key(), "main"),
                        "run",
                        profile.binding("shell", "hands")
                                .call("call", DurableJson.value(Map.of())));
        try (var records = JdbcRecordStore.sqlite(directory.resolve("preflight.db"));
                var hands =
                        new ManagedHandsExecutors(
                                records,
                                platform,
                                (p, b) -> provider,
                                mock(ManagedMcpClients.class),
                                null,
                                2,
                                1,
                                2,
                                error -> fail(error))) {
            hands.resolve(request).validateStart(request);
            verify(provider).validateStart(request);
            verify(provider, never()).startExecution(any());
            var forged =
                    new ExecutionRequest(
                            "execution",
                            new ThreadKey(profile.session().key(), "main"),
                            "run",
                            new ToolCall("call", "hands", "shell", DurableJson.value(Map.of())));
            assertEquals(
                    DurableException.Code.INCOMPATIBLE,
                    assertThrows(DurableException.class, () -> hands.resolve(forged)).code());
        }
    }

    @Test
    void batchRunsLeavesConcurrentlyAndPreservesBindingAndAttributedOutput() throws Exception {
        var profile = ManagedSandboxesTest.profile("batch");
        var platform = mock(ManagedRuntimeClient.class);
        when(platform.profile(profile.session().key())).thenReturn(profile);
        var gate = new CountDownLatch(1);
        var started = new CountDownLatch(2);
        var preflights = new AtomicInteger();
        var errors = new CopyOnWriteArrayList<Throwable>();
        var provider =
                new Executor() {
                    public Capabilities capabilities() {
                        return new Capabilities(false, false, false, true);
                    }

                    public void validateStart(ExecutionRequest request) {
                        profile.binding("shell", "platform-leaf").verify(request);
                        preflights.incrementAndGet();
                    }

                    public ExecutionResult startExecution(ExecutionRequest request) {
                        started.countDown();
                        try {
                            if (!gate.await(10, TimeUnit.SECONDS))
                                throw new IllegalStateException("Batch serialized");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            return ExecutionResult.unknown("interrupted");
                        }
                        return new ExecutionResult(
                                ExecutionState.SUCCEEDED,
                                request.executionId(),
                                DurableJson.value("done"),
                                null);
                    }

                    public ExecutionResult query(ExecutionRequest request, String handle) {
                        return ExecutionResult.unknown("unqueryable");
                    }

                    public ExecutionResult cancel(ExecutionRequest request, String handle) {
                        return ExecutionResult.unknown("unqueryable");
                    }

                    public OutputPage output(ExecutionRequest request, long offset) {
                        var bytes = request.call().callId().getBytes(StandardCharsets.UTF_8);
                        return new OutputPage(
                                0,
                                bytes.length,
                                Base64.getEncoder().encodeToString(bytes),
                                bytes.length,
                                true,
                                null);
                    }
                };
        var call = Map.of("name", "shell", "arguments", Map.of("command", "fixture"));
        var request =
                new ExecutionRequest(
                        "batch-execution",
                        new ThreadKey(profile.session().key(), "main"),
                        "run",
                        profile.binding("batch", "hands")
                                .call(
                                        "batch-call",
                                        DurableJson.value(Map.of("calls", List.of(call, call)))));
        try (var records = JdbcRecordStore.sqlite(directory.resolve("batch.db"));
                var hands =
                        new ManagedHandsExecutors(
                                records,
                                platform,
                                (p, b) -> provider,
                                mock(ManagedMcpClients.class),
                                null,
                                2,
                                1,
                                2,
                                errors::add)) {
            hands.start();
            var executor = hands.resolve(request);
            executor.validateStart(request);
            executor.startExecution(request);
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (started.getCount() != 0 && System.nanoTime() < deadline) {
                executor.query(request, null);
                Thread.sleep(20);
            }
            assertEquals(0, started.getCount(), "Both leaves must start before either completes");
            gate.countDown();
            var result = executor.query(request, null);
            while (!result.state().terminal() && System.nanoTime() < deadline) {
                Thread.sleep(20);
                result = executor.query(request, null);
            }
            assertEquals(ExecutionState.SUCCEEDED, result.state());
            assertEquals(2, preflights.get());
            assertEquals(false, executor.capabilities().output());
            var results = result.result().required("results");
            assertEquals("batch-0", results.get(0).required("callId").asText());
            assertEquals("batch-1", results.get(1).required("callId").asText());
            assertTrue(errors.isEmpty(), errors.toString());
        } finally {
            gate.countDown();
        }
    }
}
