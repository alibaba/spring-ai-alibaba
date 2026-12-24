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
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.Executor;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.agentservice.execution.AgentExecution;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedAccess;
import io.ma.managed.server.durable.ManagedActivity;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Platform child configuration and inherited caller; child execution uses ordinary Durable Runs. */
public final class ManagedChildren implements Executor {
    private final AgentExecution runtime;
    private final RecordStore records;
    private final ManagedProfileStore profiles;
    private final TurnAdmissions admissions;

    public ManagedChildren(
            AgentExecution runtime,
            RecordStore records,
            ManagedProfileStore profiles,
            TurnAdmissions admissions) {
        this.runtime = runtime;
        this.records = records;
        this.profiles = profiles;
        this.admissions = admissions;
    }

    public Capabilities capabilities() {
        return new Capabilities(true, true, true);
    }

    public ExecutionResult startExecution(ExecutionRequest request) {
        var existing = query(request, null);
        if (existing.state() != ExecutionState.NOT_FOUND) return existing;
        if (jobTool(request)) return job(request);
        var parent = profiles.get(request.session());
        String worker = worker(request);
        var target = parent.tool("agent__" + worker);
        if (target.kind() != ManagedProfile.Kind.CHILD)
            throw new SecurityException("Child target required");
        var key = childSession(request);
        var template = DurableJson.convert(target.target(), ManagedProfile.class);
        var child =
                new ManagedProfile(
                        ManagedProfile.specification(
                                key,
                                template.binding().definitionVersion(),
                                template.binding().stateVersion()),
                        template.tenant(),
                        template.namespace(),
                        template.owner(),
                        template.resolved(),
                        template.model(),
                        template.tools());
        if (!parent.owner().equals(child.owner()))
            throw new SecurityException("Child owner differs");
        profiles.admit(child, profiles.policy(request.session()));
        var actor =
                records.snapshot(
                        request.thread().storageKey(),
                        tx -> tx.get(TurnAdmissions.RUN + request.turnId()));
        records.transaction(
                key.storageKey(),
                tx -> {
                    tx.put("platform:parent", DurableJson.value(request.session()));
                    if ("shared".equals(template.resolved().path("workspaceMode").asText()))
                        tx.put("platform:sandbox-owner", DurableJson.value(request.session()));
                    return null;
                });
        records.transaction(
                ManagedProfileStore.primaryThread(request.session()).storageKey(),
                tx -> {
                    var root = tx.get(ManagedActivity.ROOT);
                    tx.scope(ManagedTasks.scope(key))
                            .put(
                                    ManagedActivity.ROOT,
                                    root == null
                                            ? DurableJson.value(
                                                    new ManagedActivity.Target(
                                                            request.session(), request.turnId()))
                                            : root);
                    tx.put(
                            ManagedTasks.edgePart(key),
                            DurableJson.value(
                                    new ManagedTasks.Edge(
                                            request.session(),
                                            request.turnId(),
                                            key,
                                            worker,
                                            request.executionId(),
                                            detached(request),
                                            tx.now())));
                    tx.put(
                            "platform:child:" + DurableJson.hash(request.executionId()),
                            DurableJson.value(key));
                    return null;
                });
        if (parent.collaborative()) {
            if (!parent.resolved().path("teamwork").asBoolean() || detached(request))
                throw new SecurityException("Team delegation required");
            records.transaction(
                    ManagedTasks.scope(key),
                    tx -> {
                        tx.put(
                                ManagedAccess.ROOT,
                                DurableJson.value(ManagedTasks.scope(request.session())));
                        tx.put("platform:rootRunId", DurableJson.value(request.turnId()));
                        return null;
                    });
        }
        admissions.submit(
                key,
                request.executionId(),
                request.call().arguments().required("input"),
                actor.required("actor"),
                actor.path("maxModelCalls").asLong(100));
        return query(request, null);
    }

    private static boolean detached(ExecutionRequest request) {
        return request.call().name().equals("start_job");
    }

    private static String worker(ExecutionRequest request) {
        return detached(request)
                ? request.call().arguments().required("agent").asText()
                : request.call().name().substring("agent__".length());
    }

    private static boolean jobTool(ExecutionRequest request) {
        return switch (request.call().name()) {
            case "get_job", "list_jobs", "update_job" -> true;
            default -> false;
        };
    }

    private static String jobResult(ExecutionRequest request) {
        return "platform:job-result:" + DurableJson.hash(request.executionId());
    }

    private ExecutionResult job(ExecutionRequest request) {
        // Freeze read results as well: a retried read must not silently advance the router's
        // evidence.
        var result = new ManagedTasks(runtime, records).job(request);
        JsonNode saved =
                records.transaction(
                        request.thread().storageKey(),
                        tx -> {
                            String part = jobResult(request);
                            var prior = tx.get(part);
                            if (prior != null) return prior;
                            tx.put(part, result);
                            return result;
                        });
        return new ExecutionResult(ExecutionState.SUCCEEDED, null, saved, null);
    }

    public ExecutionResult query(ExecutionRequest request, String handle) {
        if (jobTool(request)) {
            var saved =
                    records.snapshot(
                            request.thread().storageKey(), tx -> tx.get(jobResult(request)));
            return saved == null
                    ? ExecutionResult.missing()
                    : new ExecutionResult(ExecutionState.SUCCEEDED, null, saved, null);
        }
        var key = childSession(request);
        var receipt = childAdmission(key, request);
        if (receipt.isEmpty()) return ExecutionResult.missing();
        String turnId = receipt.get().turnId();
        if (handle != null && !handle.equals(turnId))
            throw new IllegalArgumentException("Child Turn handle differs");
        if (detached(request)) {
            // Recovery may arrive here after admission but before the start receipt was applied.
            records.transaction(
                    request.thread().storageKey(),
                    tx -> {
                        if (tx.get(ManagedTasks.reportPart(key)) == null)
                            tx.schedule(
                                    ManagedTasks.REPORTS,
                                    key.sessionId(),
                                    tx.now(),
                                    tx.get(ManagedTasks.edgePart(key)));
                        return null;
                    });
            return new ExecutionResult(
                    ExecutionState.SUCCEEDED,
                    turnId,
                    DurableJson.value(
                            Map.of(
                                    "taskId",
                                    key.sessionId(),
                                    "runId",
                                    turnId,
                                    "worker",
                                    worker(request),
                                    "accepted",
                                    true)),
                    null);
        }
        var turn = runtime.turn(key, turnId);
        var state =
                switch (turn.status()) {
                    case SUCCEEDED -> ExecutionState.SUCCEEDED;
                    case FAILED -> ExecutionState.FAILED;
                    case CANCELLED -> ExecutionState.CANCELLED;
                    default -> ExecutionState.RUNNING;
                };
        // A specialist failure is evidence for the router. Siblings can still finish.
        if (state == ExecutionState.FAILED)
            return new ExecutionResult(
                    ExecutionState.SUCCEEDED,
                    turnId,
                    DurableJson.value(
                            Map.of(
                                    "worker",
                                    worker(request),
                                    "status",
                                    "FAILED",
                                    "error",
                                    turn.error() == null ? "Specialist failed" : turn.error())),
                    null);
        return new ExecutionResult(state, turnId, turn.output(), turn.error());
    }

    private Optional<TurnReceipt> childAdmission(SessionKey key, ExecutionRequest request) {
        try {
            return runtime.admission(ManagedProfileStore.primaryThread(key), request.executionId());
        } catch (DurableException missing) {
            if (missing.code() != DurableException.Code.NOT_FOUND) throw missing;
            return Optional.empty();
        }
    }

    // Unlike cancel(), verification cannot admit a missing child, schedule a job
    // or load tool arguments after the caller has lost execution authority.
    Optional<SessionKey> cancellationTarget(SessionKey parent, String run, String executionId) {
        return records.snapshot(
                ManagedTasks.scope(parent),
                tx -> {
                    var link = tx.get("platform:child:" + DurableJson.hash(executionId));
                    if (link == null) return Optional.empty();
                    var child = DurableJson.convert(link, SessionKey.class);
                    var record = tx.get(ManagedTasks.edgePart(child));
                    if (record == null) return Optional.empty();
                    var edge = DurableJson.convert(record, ManagedTasks.Edge.class);
                    if (edge.detached()
                            || !parent.equals(edge.parent())
                            || !child.equals(edge.child())
                            || !parent.namespace().equals(child.namespace())
                            || !run.equals(edge.parentRunId())
                            || !executionId.equals(edge.executionId())) {
                        return Optional.empty();
                    }
                    return Optional.of(child);
                });
    }

    static SessionKey childSession(ExecutionRequest request) {
        return new SessionKey(
                request.session().namespace(),
                "child-" + DurableJson.hash(List.of(request.thread(), request.executionId())));
    }

    public ExecutionResult cancel(ExecutionRequest request, String handle) {
        var result = query(request, handle);
        if (jobTool(request) || detached(request))
            return result.state() == ExecutionState.NOT_FOUND
                    ? new ExecutionResult(ExecutionState.CANCELLED, null, null, null)
                    : result;
        // Persist the deterministic child admission before cancellation. A delayed start must
        // observe the same cancelled Run, rather than creating work after an empty query.
        if (result.state() == ExecutionState.NOT_FOUND) result = startExecution(request);
        if (!result.state().terminal())
            runtime.command(
                    childSession(request),
                    result.handle(),
                    "cancel",
                    "parent-cancel:" + request.executionId());
        return query(request, result.handle());
    }
}
