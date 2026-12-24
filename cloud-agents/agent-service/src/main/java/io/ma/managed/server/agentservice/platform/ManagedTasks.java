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

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.Interaction;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.agentservice.execution.AgentExecution;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** Read live Turns through their admitted parent edges. A caller never supplies a child namespace. */
final class ManagedTasks {
    static final String REPORTS = "platform-job-reports";
    private static final String EDGES = "platform:edge:";
    private final AgentExecution runtime;
    private final RecordStore records;

    ManagedTasks(AgentExecution runtime, RecordStore records) {
        this.runtime = runtime;
        this.records = records;
    }

    long modelCalls(SessionKey root, String runId) {
        return runtime.request(root, "usage", DurableJson.value(Map.of("runId", runId)), "read")
                .required("modelCalls")
                .asLong();
    }

    record Edge(
            SessionKey parent,
            String parentRunId,
            SessionKey child,
            String worker,
            String executionId,
            boolean detached,
            long createdAt) {}

    record Task(
            String sessionId,
            String runId,
            String rootRunId,
            String parentId,
            String parentRunId,
            String worker,
            boolean detached,
            String status,
            JsonNode output,
            String error,
            List<Interaction> pending,
            String reportRunId) {}

    record Tree(
            List<Task> tasks, int succeeded, int failed, int cancelled, int active, int pending) {}

    static String scope(SessionKey key) {
        return ManagedProfileStore.primaryThread(key).storageKey();
    }

    static String edgePart(SessionKey key) {
        return EDGES + key.sessionId();
    }

    static String reportPart(SessionKey key) {
        return "platform:report:" + key.sessionId();
    }

    Optional<TurnView> child(Edge edge) {
        try {
            return runtime.admission(
                            ManagedProfileStore.primaryThread(edge.child()), edge.executionId())
                    .map(r -> runtime.turn(edge.child(), r.turnId()));
        } catch (DurableException ex) {
            if (ex.code() != DurableException.Code.NOT_FOUND) throw ex;
            return Optional.empty();
        }
    }

    void retryEdge(SessionKey root, String rootRun, SessionKey child, String worker, String id) {
        records.transaction(
                scope(root),
                tx -> {
                    String name = EDGES + "retry:" + id;
                    if (tx.get(name) == null)
                        tx.put(
                                name,
                                DurableJson.value(
                                        new Edge(
                                                root, rootRun, child, worker, id, false,
                                                tx.now())));
                    return null;
                });
    }

    private List<Edge> edges(SessionKey parent) {
        return records.snapshot(
                scope(parent),
                tx -> {
                    var all = new ArrayList<Edge>();
                    String after = null;
                    while (true) {
                        var page = tx.parts(EDGES, after, 100);
                        for (var part : page) {
                            var edge = DurableJson.convert(part.value(), Edge.class);
                            if (!edge.parent().equals(parent))
                                throw new SecurityException("Parent mismatch");
                            all.add(edge);
                            after = part.key();
                        }
                        if (page.size() < 100) break;
                    }
                    all.sort(Comparator.comparingLong(Edge::createdAt));
                    return all;
                });
    }

    JsonNode job(ExecutionRequest request) {
        var call = request.call();
        var jobs = edges(request.session()).stream().filter(Edge::detached).toList();
        if (call.name().equals("list_jobs")) {
            var items = new ArrayList<Object>();
            for (var edge : jobs.subList(Math.max(0, jobs.size() - 32), jobs.size())) {
                child(edge)
                        .ifPresent(
                                turn ->
                                        items.add(
                                                Map.of(
                                                        "taskId",
                                                        edge.child().sessionId(),
                                                        "worker",
                                                        edge.worker(),
                                                        "runId",
                                                        turn.turnId(),
                                                        "status",
                                                        turn.status().name())));
            }
            return DurableJson.value(items);
        }
        String id = call.arguments().required("taskId").asText();
        for (var edge : jobs)
            if (edge.child().sessionId().equals(id)) {
                var turn = child(edge).orElseThrow();
                if (call.name().equals("get_job")) {
                    var item =
                            DurableJson.value(
                                    Map.of(
                                            "taskId",
                                            id,
                                            "worker",
                                            edge.worker(),
                                            "runId",
                                            turn.turnId(),
                                            "status",
                                            turn.status().name(),
                                            "output",
                                            turn.output() == null ? "" : turn.output(),
                                            "error",
                                            turn.error() == null ? "" : turn.error()));
                    return item;
                }
                if (turn.status().terminal())
                    return DurableJson.value(
                            Map.of("status", turn.status().name(), "updated", false));
                var result =
                        runtime.command(
                                edge.child(),
                                turn.turnId(),
                                "steer",
                                "job-steer:" + request.executionId(),
                                "input",
                                call.arguments().required("input"));
                return DurableJson.value(result);
            }
        return DurableJson.value(Map.of("error", "Unknown background job in this session"));
    }

    Tree tree(SessionKey root, String runId) {
        var tasks = new ArrayList<Task>();
        var roots = runId.isBlank() ? runtime.turns(root) : List.of(runtime.turn(root, runId));
        var children = edges(root).stream().collect(Collectors.groupingBy(Edge::parentRunId));
        for (var turn : roots) {
            add(tasks, root, turn, turn.turnId(), null);
            for (var edge : children.getOrDefault(turn.turnId(), List.of()))
                descend(tasks, edge, turn.turnId(), 1);
        }
        int done = 0, failed = 0, cancelled = 0, active = 0, pending = 0;
        for (var t : tasks) {
            pending += t.pending().size();
            if (t.parentId() == null) continue;
            switch (t.status()) {
                case "SUCCEEDED" -> done++;
                case "FAILED" -> failed++;
                case "CANCELLED", "CONVERTED" -> cancelled++;
                default -> active++;
            }
        }
        return new Tree(tasks, done, failed, cancelled, active, pending);
    }

    private void descend(List<Task> tasks, Edge edge, String rootRunId, int depth) {
        if (depth > 8) throw new IllegalStateException("Child depth exceeded");
        var turn = child(edge);
        if (turn.isEmpty()) return;
        add(tasks, edge.child(), turn.get(), rootRunId, edge);
        for (var next : edges(edge.child()))
            if (next.parentRunId().equals(turn.get().turnId()))
                descend(tasks, next, rootRunId, depth + 1);
    }

    private void add(List<Task> tasks, SessionKey key, TurnView turn, String rootRunId, Edge edge) {
        List<Interaction> pending =
                turn.status().terminal()
                        ? List.of()
                        : runtime.interactions(key, turn.turnId()).stream()
                                .filter(i -> !i.automatic())
                                .toList();
        var report =
                edge == null || !edge.detached()
                        ? null
                        : records.snapshot(scope(edge.parent()), tx -> tx.get(reportPart(key)));
        tasks.add(
                new Task(
                        key.sessionId(),
                        turn.turnId(),
                        rootRunId,
                        edge == null ? null : edge.parent().sessionId(),
                        edge == null ? null : edge.parentRunId(),
                        edge == null ? "router" : edge.worker(),
                        edge != null && edge.detached(),
                        turn.status().name(),
                        turn.output(),
                        turn.error(),
                        pending,
                        report == null ? null : report.path("runId").asText(null)));
    }

    Object control(SessionKey root, String op, JsonNode payload, String command) {
        String rootRun = DurableJson.text(payload.required("rootRunId").asText(), "rootRunId");
        String sessionId = payload.required("sessionId").asText();
        String run = payload.required("runId").asText();
        var target =
                tree(root, rootRun).tasks().stream()
                        .filter(
                                t ->
                                        t.parentId() != null
                                                && t.sessionId().equals(sessionId)
                                                && t.runId().equals(run))
                        .findFirst()
                        .orElseThrow(() -> new SecurityException("Task is outside this Run"));
        var child = new SessionKey(root.namespace(), target.sessionId());
        String id = "parent:" + DurableJson.hash(List.of(root, command));
        return switch (op) {
            case "respondTask" ->
                    runtime.command(
                            child,
                            run,
                            "respond",
                            id,
                            "interactionId",
                            payload.required("interactionId"),
                            "response",
                            payload.required("response"));
            case "steerTask" ->
                    runtime.command(child, run, "steer", id, "input", payload.required("input"));
            case "cancelTask" -> runtime.command(child, run, "cancel", id);
            default -> throw new IllegalArgumentException("Unknown task control");
        };
    }

    void stopBackground(SessionKey key, String command) {
        for (var edge : edges(key))
            if (edge.detached())
                child(edge)
                        .filter(t -> !t.status().terminal())
                        .ifPresent(
                                t ->
                                        runtime.command(
                                                edge.child(),
                                                t.turnId(),
                                                "cancel",
                                                "archive:" + command + ":" + edge.executionId()));
    }
}
