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

import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.Executor;
import io.agentscope.durable.LiveEvents;
import io.agentscope.durable.ToolBinding;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.durable.worker.BatchExecutor;
import io.agentscope.durable.worker.TransactionalExecutionStore;
import io.agentscope.durable.worker.WorkerRuntime;
import io.agentscope.extensions.durable.mcp.McpExecutor;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/** Platform resolution only; Durable owns attempts, cancellation, batches and output. */
public final class ManagedHandsExecutors implements AutoCloseable {
    private final ManagedRuntimeClient platform;
    private final BiFunction<ManagedProfile, ToolBinding, Executor> sandboxes;
    private final ManagedMcpClients mcpClients;
    private final WorkerRuntime children;
    private final BatchExecutor batches;

    public ManagedHandsExecutors(
            RecordStore records,
            ManagedRuntimeClient platform,
            BiFunction<ManagedProfile, ToolBinding, Executor> sandboxes,
            ManagedMcpClients mcpClients,
            LiveEvents liveEvents,
            int parallelism,
            int recoveryParallelism,
            int batchParallelism,
            Consumer<Throwable> errors) {
        this.platform = platform;
        this.sandboxes = sandboxes;
        this.mcpClients = mcpClients;
        var worker = WorkerRuntime.builder();
        if (liveEvents != null) worker.liveEvents(liveEvents);
        children =
                worker.executionStore(
                                new TransactionalExecutionStore(records, "platform-batch-children"))
                        .resolver(request -> resolve(request, true))
                        .parallelism(parallelism)
                        .recoveryParallelism(recoveryParallelism)
                        .onError(errors)
                        .build();
        batches =
                new BatchExecutor(
                        records,
                        children.localExecutor(),
                        BatchExecutor.Mode.PARALLEL,
                        batchParallelism);
    }

    public void start() {
        children.start();
    }

    public Executor resolve(ExecutionRequest request) {
        return resolve(request, false);
    }

    private Executor resolve(ExecutionRequest request, boolean child) {
        String route = child ? "platform-leaf" : "hands";
        if (!route.equals(request.call().executor()))
            throw new SecurityException("Invalid Hands route");
        var profile = platform.profile(request.session());
        var tool = profile.tool(request.call().name());
        var binding = profile.binding(request.call().name(), route);
        binding.verify(request);
        if (child
                && tool.kind() != ManagedProfile.Kind.SANDBOX
                && tool.kind() != ManagedProfile.Kind.MCP)
            throw new SecurityException("Hands batches only admit leaf tool calls");
        return switch (tool.kind()) {
            case DEVICE, ISSUE ->
                    new ManagedRemoteOperation(
                            platform,
                            tool.kind() == ManagedProfile.Kind.ISSUE ? "team-issue" : "device");
            case SANDBOX -> sandboxes.apply(profile, binding);
            case MCP -> {
                // WorkerRuntime resolves the provider before begin(). A Vault outage here
                // leaves a never-attempted operation, even for non-idempotent MCP tools.
                var server =
                        platform.call(
                                "mcp",
                                Map.of(
                                        "session",
                                        request.session(),
                                        "tool",
                                        request.call().name()));
                yield new McpExecutor(
                        binding,
                        invocation -> {
                            var arguments = arguments(invocation);
                            return McpExecutor.Target.leased(
                                    mcpClients.borrow(invocation.session(), server),
                                    tool.target().required("tool").asText(),
                                    arguments);
                        },
                        ManagedMcpClients.timeout(tool.target().required("server")));
            }
            case BATCH -> batch(profile);
            case CHILD, MEMORY, REVIEW ->
                    throw new SecurityException("Platform resources belong to Agent Service");
        };
    }

    private Executor batch(ManagedProfile profile) {
        return new Executor() {
            private ExecutionRequest normalized(ExecutionRequest request) {
                profile.binding(request.call().name(), "hands").verify(request);
                var calls = request.call().arguments().path("calls");
                if (!calls.isArray() || calls.isEmpty() || calls.size() > 128)
                    throw new IllegalArgumentException("Batch requires 1..128 calls");
                var manifest = new ArrayList<ToolCall>();
                int slot = 0;
                for (var call : calls) {
                    String name = call.required("name").asText();
                    var tool = profile.tool(name);
                    if (tool.permission() != ManagedProfile.Permission.ALLOW
                            || !List.of(ManagedProfile.Kind.MCP, ManagedProfile.Kind.SANDBOX)
                                    .contains(tool.kind()))
                        throw new SecurityException("Batch leaf needs an admitted allow policy");
                    var arguments = call.required("arguments");
                    if (!arguments.isObject())
                        throw new IllegalArgumentException("Batch arguments must be objects");
                    manifest.add(
                            profile.binding(name, "platform-leaf")
                                    .call("batch-" + slot++, arguments));
                }
                return new ExecutionRequest(
                        request.executionId(),
                        request.thread(),
                        request.turnId(),
                        new ToolCall(
                                request.call().callId(),
                                "hands",
                                request.call().name(),
                                DurableJson.value(Map.of("calls", manifest)),
                                request.call().binding(),
                                request.call().origin()));
            }

            public Capabilities capabilities() {
                return batches.capabilities();
            }

            public void validateStart(ExecutionRequest request) {
                normalized(request);
            }

            public ExecutionResult startExecution(ExecutionRequest request) {
                return batches.startExecution(normalized(request));
            }

            public ExecutionResult query(ExecutionRequest request, String handle) {
                return batches.query(normalized(request), handle);
            }

            public ExecutionResult cancel(ExecutionRequest request, String handle) {
                return batches.cancel(normalized(request), handle);
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> arguments(ExecutionRequest request) {
        if (!request.call().arguments().isObject())
            throw new IllegalArgumentException("MCP arguments must be an object");
        return DurableJson.convert(request.call().arguments(), Map.class);
    }

    public boolean drain(Duration timeout) throws InterruptedException {
        return children.drain(timeout);
    }

    public void close() {
        children.close();
    }
}
