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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.ExecutionMessages.Event;
import io.agentscope.durable.Executor;
import io.agentscope.durable.store.RecordStore;
import io.agentscope.durable.worker.TransactionalExecutionStore;
import io.agentscope.durable.worker.WorkerRuntime;
import io.ma.managed.server.durable.ManagedMq;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runtime tool transport. The local execution store fences provider starts across restarts. */
final class RuntimeHands implements AutoCloseable {
    private final URI base;
    private final String token;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ScheduledExecutorService poller =
            Executors.newSingleThreadScheduledExecutor(
                    r -> {
                        var thread = new Thread(r, "runtime-hands");
                        thread.setDaemon(true);
                        return thread;
                    });
    private final AtomicBoolean publishing = new AtomicBoolean();
    private final TransactionalExecutionStore ledger;
    private final String instance = UUID.randomUUID().toString();
    private final ScheduledExecutorService heartbeat =
            Executors.newSingleThreadScheduledExecutor(
                    r -> {
                        var thread = new Thread(r, "hands-presence");
                        thread.setDaemon(true);
                        return thread;
                    });
    private static final int CAPACITY = 4;
    private final WorkerRuntime worker;
    private final HandsMq broker;
    private volatile boolean running;

    RuntimeHands(
            String url,
            String token,
            RecordStore records,
            ManagedRuntimeClient platform,
            ManagedHandsExecutors hands,
            ManagedMq mq,
            String target) {
        broker = mq == null ? null : new HandsMq(mq, token, this, target);
        base = URI.create(url);
        this.token = token;
        if (base.getHost() == null
                || base.getUserInfo() != null
                || !("http".equals(base.getScheme()) || "https".equals(base.getScheme())))
            throw new IllegalArgumentException("Invalid Runtime origin");
        ledger =
                new TransactionalExecutionStore(
                        records,
                        "platform-runtime-hands",
                        key -> {
                            if (broker != null) wakePublisher();
                        });
        worker =
                WorkerRuntime.builder()
                        .parallelism(CAPACITY)
                        .executionStore(ledger)
                        .authorizeStart(
                                request -> {
                                    try {
                                        platform.call(
                                                "execution-start",
                                                Map.of(
                                                        "session",
                                                        request.session(),
                                                        "request",
                                                        request));
                                        return Optional.empty();
                                    } catch (SecurityException denied) {
                                        return Optional.of("Tool execution denied");
                                    }
                                })
                        .resolver(hands::resolve)
                        .build();
    }

    private JsonNode rpc(String op, JsonNode payload) throws IOException, InterruptedException {
        var request =
                HttpRequest.newBuilder(base.resolve("/v1/execution/" + op))
                        .timeout(Duration.ofSeconds(12))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + token)
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        DurableJson.value(
                                                        Map.of(
                                                                "version",
                                                                "agentrt.v1",
                                                                "data",
                                                                payload))
                                                .toString()))
                        .build();
        var response =
                http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200)
            throw new IOException("Runtime " + op + " status " + response.statusCode());
        var body = DurableJson.parse(response.body());
        if (!"agentrt.v1".equals(body.path("version").asText()))
            throw new IOException("Unknown protocol");
        return body.required("data");
    }

    static ExecutionRequest request(JsonNode job) {
        var binding = job.required("binding");
        var metadata = binding.required("metadata");
        var session =
                new SessionKey(
                        metadata.required("sessionNamespace").asText(),
                        job.required("sessionId").asText());
        var thread = new ThreadKey(session, job.required("threadId").asText());
        var call =
                new ToolCall(
                        job.required("callId").asText(),
                        "hands",
                        job.required("name").asText(),
                        job.required("args"),
                        metadata.required("binding").asText());
        return new ExecutionRequest(
                job.required("executionId").asText(),
                thread,
                job.required("turnId").asText(),
                call);
    }

    @FunctionalInterface
    interface Admission {
        String check() throws IOException, InterruptedException;
    }

    private String admission(JsonNode job) throws IOException, InterruptedException {
        return rpc(
                        "renew",
                        DurableJson.value(
                                Map.of(
                                        "sessionId", job.required("sessionId"),
                                        "executionId", job.required("executionId"),
                                        "iteration", job.required("iteration"),
                                        "admit", true)))
                .required("admission")
                .asText();
    }

    static ObjectNode observe(Executor engine, JsonNode job, Admission admission)
            throws IOException, InterruptedException {
        var execution = request(job);
        String id = execution.executionId();
        // The query/start boundary only talks to WorkerRuntime's durable ledger.
        // A repeated admission shares the original identity and never directly retries an MCP call.
        ExecutionResult decision;
        if ("cancel".equals(job.required("action").asText())) {
            decision = engine.cancel(execution, id);
        } else {
            decision = engine.query(execution, id);
            if (decision.state() == ExecutionState.NOT_FOUND && !job.hasNonNull("handle")) {
                // A missing ledger entry is permission to query, not permission to start.
                // Recheck the live grant after query, including on an expired lease recovery.
                var permission = admission.check();
                if ("deferred".equals(permission)) throw new IOException("Execution grant pending");
                if ("allowed".equals(permission)) decision = engine.startExecution(execution);
            }
        }
        return outcome(execution, decision)
                .put("iteration", job.required("iteration").asLong())
                .put("receiptId", UUID.randomUUID().toString());
    }

    private static ObjectNode outcome(ExecutionRequest execution, ExecutionResult decision) {
        String id = execution.executionId();
        var result =
                (ObjectNode)
                        DurableJson.value(
                                Map.of(
                                        "sessionId",
                                        execution.session().sessionId(),
                                        "executionId",
                                        id));
        return switch (decision.state()) {
            case RUNNING, PENDING ->
                    result.put("status", "running").put("handle", id).put("retryAfter", 350);
            case CANCELLED -> result.put("status", "canceled");
            case NOT_FOUND, UNKNOWN ->
                    result.put("status", "unknown")
                            .put("reason", "Provider outcome requires reconciliation");
            case SUCCEEDED -> result.put("status", "succeeded").set("result", decision.result());
            case FAILED, DENIED ->
                    result.put("status", "failed").put("result", "Managed tool execution failed");
        };
    }

    JsonNode claim(JsonNode payload) throws IOException, InterruptedException {
        if (broker != null) ((ObjectNode) payload).put("instanceId", instance);
        var job = rpc("claim", payload).get("job");
        if (job == null || job.isNull() || !running) return null;
        var update = observe(worker.localExecutor(), job, () -> admission(job));
        if (broker != null && "running".equals(update.path("status").asText())) {
            // Only an insurance check. The transactional ledger pushes the terminal result.
            update.put("retryAfter", 30_000);
        }
        return update;
    }

    void report(JsonNode result) throws IOException, InterruptedException {
        rpc(result.path("completion").asBoolean() ? "complete" : "observe", result);
    }

    static ObjectNode completion(Event event) {
        return outcome(event.request(), event.result())
                .put("handle", event.request().executionId())
                .put("receiptId", event.eventId())
                .put("completion", true);
    }

    // Coalesce post-commit hints. The periodic scan also picks up publications
    // abandoned by another process, including a crash after send but before ACK.
    private void wakePublisher() {
        if (!running || !publishing.compareAndSet(false, true)) return;
        poller.execute(
                () -> {
                    boolean more = false;
                    try {
                        for (int i = 0; running && i < 32; i++) {
                            var pages = ledger.claimPublications(1, 1, Duration.ofSeconds(30));
                            if (pages.isEmpty()) return;
                            var page = pages.get(0).publication();
                            var event = page.events().get(0);
                            if (event.result().state().terminal()) broker.send(completion(event));
                            ledger.finishPublication(page, true);
                        }
                        more = true;
                    } catch (Exception failure) {
                        if (failure instanceof InterruptedException)
                            Thread.currentThread().interrupt();
                        if (running)
                            System.getLogger(RuntimeHands.class.getName())
                                    .log(
                                            System.Logger.Level.WARNING,
                                            "Hands publication deferred: "
                                                    + failure.getClass().getSimpleName());
                    } finally {
                        publishing.set(false);
                        if (more) wakePublisher();
                    }
                });
    }

    private void poll() {
        if (!running) return;
        try {
            var result = claim(DurableJson.value(Map.of("waitMs", 10000)));
            if (result != null) report(result);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            if (running)
                System.getLogger(RuntimeHands.class.getName())
                        .log(
                                System.Logger.Level.WARNING,
                                "Runtime tool reconciliation deferred: "
                                        + failure.getClass().getSimpleName());
            if (running) poller.schedule(this::poll, 2, TimeUnit.SECONDS);
            return;
        }
        if (running) poller.execute(this::poll);
    }

    private void register() {
        if (!running) return;
        try {
            rpc(
                    "presence",
                    DurableJson.value(
                            Map.of("instanceId", instance, "capacity", CAPACITY, "version", "1")));
        } catch (InterruptedException stop) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException error) {
            System.getLogger(RuntimeHands.class.getName())
                    .log(System.Logger.Level.WARNING, "Hands registration deferred");
        }
    }

    public void start() {
        worker.start();
        running = true;
        if (broker == null) poller.execute(this::poll);
        else {
            register();
            heartbeat.scheduleWithFixedDelay(this::register, 5, 5, TimeUnit.SECONDS);
            broker.start();
            poller.scheduleWithFixedDelay(this::wakePublisher, 0, 2, TimeUnit.SECONDS);
        }
    }

    public boolean isRunning() {
        return running;
    }

    public boolean drain(Duration timeout) throws InterruptedException {
        running = false;
        heartbeat.shutdownNow();
        poller.shutdownNow();
        if (broker != null) broker.close();
        return worker.drain(timeout);
    }

    @Override
    public void close() {
        running = false;
        heartbeat.shutdownNow();
        poller.shutdownNow();
        if (broker != null) broker.close();
        worker.close();
    }
}
