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
package io.ma.managed.server.agentservice.execution.agentscope;

import static io.ma.managed.server.durable.ManagedProfileStore.POLICY;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.SessionBackend;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.TransactionalSessionBackend.CommitPrerequisite;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedAccess;
import io.ma.managed.server.durable.ManagedActivity;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.durable.ManagedStageTiming;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Platform authorization and per-Turn budgets stored with their Durable admission. */
public final class ManagedAdmissions implements TurnAdmissions {
    private final RecordStore records;
    private final SessionBackend backend;
    private final DurableRuntime runtime;
    private final ManagedProfileStore profiles;

    public ManagedAdmissions(
            RecordStore records, DurableRuntime runtime, ManagedProfileStore profiles) {
        this.records = records;
        this.backend = runtime.backend();
        this.runtime = runtime;
        this.profiles = profiles;
    }

    @Override
    public SubmitReceipt submit(
            SessionKey session,
            String requestId,
            JsonNode input,
            JsonNode actor,
            long maxModelCalls) {
        return submit(profiles.get(session), requestId, input, actor, maxModelCalls, null, null);
    }

    /** Store the public command receipt in the same transaction that admits the Turn. */
    @Override
    public SubmitReceipt submitCommand(
            ManagedProfile profile,
            String requestId,
            JsonNode payload,
            JsonNode actor,
            Consumer<SessionKey> refreshPolicy) {
        return submit(
                profile,
                requestId,
                payload.required("input"),
                actor,
                payload.path("maxModelCalls").asLong(100),
                payload,
                refreshPolicy);
    }

    private SubmitReceipt submit(
            ManagedProfile profile,
            String requestId,
            JsonNode input,
            JsonNode actor,
            long maxModelCalls,
            JsonNode commandPayload,
            Consumer<SessionKey> refreshPolicy) {
        DurableJson.text(requestId, "requestId");
        if (maxModelCalls < 1 || maxModelCalls > 1000)
            throw new IllegalArgumentException("Model budget must be 1..1000");
        input = DurableJson.value(TurnAdmissions.input(input));
        DurableProtocol.validate("input", input);
        var session = profile.session().key();
        var entry = new Admission(requestId, input, actor, profile.owner(), maxModelCalls);
        var thread = ManagedProfileStore.primaryThread(session);
        String commandPart = commandPayload == null ? null : TurnAdmissions.commandPart(requestId);
        String commandDigest =
                commandPayload == null
                        ? null
                        : DurableJson.hash(List.of("submit", commandPayload, actor));
        SessionBackend.AdmissionPolicy admit =
                (tx, receipt) -> {
                    String runPart = RUN + receipt.turnId();
                    tx.prefetch(
                            commandPart == null
                                    ? List.of(POLICY, runPart, "platform:lifecycle")
                                    : List.of(POLICY, runPart, "platform:lifecycle", commandPart));
                    var policy = ManagedProfileStore.currentPolicy(tx);
                    if (policy == null)
                        throw new DurableException(
                                DurableException.Code.NOT_FOUND, "Managed Session not admitted");
                    if (refreshPolicy != null && policy.path("valid_until").asLong() <= tx.now())
                        throw new PolicyRefreshRequired();
                    ManagedAccess.authorize(tx, profile.owner(), actor, policy, "invoke");
                    var lifecycle = tx.get("platform:lifecycle");
                    if (commandPart != null && lifecycle != null) {
                        if ("deleted".equals(lifecycle.asText())) throw new SessionDeleted();
                        if (!"active".equals(lifecycle.asText()))
                            throw new SecurityException("Session is archived");
                    }
                    var previousCommand = commandPart == null ? null : tx.get(commandPart);
                    if (previousCommand != null
                            && !commandDigest.equals(previousCommand.required("digest").asText()))
                        throw new DurableException(
                                DurableException.Code.CONFLICT, "Command identity reused");
                    var previous = tx.get(runPart);
                    if (previous != null) {
                        if (!DurableJson.hash(previous).equals(DurableJson.hash(entry)))
                            throw new DurableException(
                                    DurableException.Code.CONFLICT, "Admission identity reused");
                    } else {
                        if (lifecycle != null && !"active".equals(lifecycle.asText()))
                            throw new DurableException(
                                    DurableException.Code.CONFLICT, "Session is not active");
                        tx.put(runPart, DurableJson.value(entry));
                        ManagedAccess.grant(tx, receipt.turnId(), policy, DurableJson.value(entry));
                        ManagedActivity.track(tx, session, receipt.turnId(), actor);
                        if (profile.resolved().path("teamwork").asBoolean()
                                && tx.get(ManagedAccess.ROOT) == null) {
                            var config = profile.resolved().path("teamLimits");
                            long until =
                                    tx.now() + config.path("timeoutSeconds").asLong(86400) * 1000;
                            tx.put(
                                    LIMIT + receipt.turnId(),
                                    DurableJson.value(
                                            Map.of(
                                                    "deadline",
                                                    until,
                                                    "maxParallel",
                                                    config.path("maxParallel").asInt(4),
                                                    "maxModelCalls",
                                                    Math.min(
                                                            entry.maxModelCalls(),
                                                            config.path("maxModelCalls")
                                                                    .asLong(100)),
                                                    "used",
                                                    0)));
                            tx.schedule(
                                    DEADLINES,
                                    receipt.turnId(),
                                    until,
                                    DurableJson.value(profile.session().key()));
                        }
                    }
                    if (commandPart != null && previousCommand == null)
                        tx.put(
                                commandPart,
                                DurableJson.value(
                                        Map.of(
                                                "digest",
                                                commandDigest,
                                                "operation",
                                                "submit",
                                                "payload",
                                                commandPayload,
                                                "result",
                                                new SubmitReceipt(requestId, receipt.turnId()))));
                };
        try {
            try {
                return submitWithSession(profile, thread, requestId, entry, admit);
            } catch (PolicyRefreshRequired expired) {
                // The admission transaction has already rolled back and released its connection.
                try (var timing =
                        ManagedStageTiming.start(
                                "service.policyRefresh",
                                ManagedStageTiming.requestIdentity(requestId))) {
                    refreshPolicy.accept(session);
                }
                return submitWithSession(profile, thread, requestId, entry, admit);
            }
        } catch (PolicyRefreshRequired stillExpired) {
            throw new DurableException(DurableException.Code.UNAVAILABLE, "Session policy expired");
        } catch (SessionDeleted deleted) {
            throw new DurableException(DurableException.Code.NOT_FOUND, "Session deleted");
        }
    }

    private SubmitReceipt submitWithSession(
            ManagedProfile profile,
            ThreadKey thread,
            String requestId,
            Admission entry,
            SessionBackend.AdmissionPolicy admit) {
        try {
            var receipt = backend.submit(thread, requestId, entry.input(), admit);
            return new SubmitReceipt(requestId, receipt.turnId());
        } catch (DurableException error) {
            if (error.code() != DurableException.Code.NOT_FOUND) throw error;
            runtime.createSession(thread.session(), profile.binding().harness());
            var receipt = backend.submit(thread, requestId, entry.input(), admit);
            return new SubmitReceipt(requestId, receipt.turnId());
        }
    }

    private static final class PolicyRefreshRequired extends RuntimeException {}

    private static final class SessionDeleted extends RuntimeException {}

    /** Used only after the host has sealed Session admission (for example, deletion). */
    @Override
    public boolean settled(SessionKey session) {
        return runtime.getSession(session).snapshot().turns().stream()
                .allMatch(run -> run.status().terminal());
    }

    /** Every descendant must have sealed admission and finished before a shared resource is removed. */
    @Override
    public boolean sandboxSettled(SessionKey root) {
        var pending = new ArrayDeque<SessionKey>();
        var visited = new HashSet<SessionKey>();
        pending.add(root);
        while (!pending.isEmpty()) {
            var session = pending.removeFirst();
            if (!root.namespace().equals(session.namespace()))
                throw new SecurityException("Child Session scope differs");
            if (!visited.add(session)) continue;
            boolean deleted =
                    records.snapshot(
                            ManagedProfileStore.primaryThread(session).storageKey(),
                            tx ->
                                    tx.get("platform:lifecycle") != null
                                            && "deleted"
                                                    .equals(tx.get("platform:lifecycle").asText()));
            if (!deleted || !settled(session)) return false;
            String after = "";
            while (true) {
                String cursor = after;
                var children =
                        records.snapshot(
                                ManagedProfileStore.primaryThread(session).storageKey(),
                                tx -> {
                                    var result = new LinkedHashMap<String, SessionKey>();
                                    for (var key : tx.keys("platform:child:", cursor, 100))
                                        result.put(
                                                key,
                                                DurableJson.convert(tx.get(key), SessionKey.class));
                                    return result;
                                });
                pending.addAll(children.values());
                if (children.size() < 100) break;
                after = children.keySet().stream().reduce((left, right) -> right).orElseThrow();
            }
        }
        return true;
    }

    /** Runs before native model-start or tool-intent facts become visible. No network I/O. */
    public static TransactionalSessionBackend.CommitPolicy policy() {
        return policy(null);
    }

    public static TransactionalSessionBackend.CommitPolicy policy(Consumer<SessionKey> refresh) {
        return (tx, definition, lease, commit) -> {
            long modelStarts =
                    commit.journal() == null
                            ? 0
                            : commit.journal().entries().stream()
                                    .filter(
                                            entry ->
                                                    "request/prepared"
                                                            .equals(entry.path("type").asText()))
                                    .count();
            if (modelStarts == 0 && commit.tools().isEmpty())
                return; // result application/cancellation must remain possible
            String runPart = RUN + lease.turnId();
            String budget = "platform:budget:" + lease.turnId();
            var parts = new ArrayList<>(List.of(runPart, POLICY, "platform:lifecycle"));
            if (modelStarts > 0) parts.addAll(List.of(budget, "platform:budget-config"));
            if (!commit.tools().isEmpty()) parts.add(ManagedProfileStore.TOOLS);
            tx.prefetch(parts);
            var admission = tx.get(runPart);
            if (admission == null)
                throw new DurableException(
                        DurableException.Code.UNAVAILABLE, "Platform admission is being recovered");
            var lifecycle = tx.get("platform:lifecycle");
            if (lifecycle != null && !"active".equals(lifecycle.asText()))
                throw new SecurityException("Session is not active");
            var policy = ManagedAccess.executionPolicy(tx, lease.turnId(), admission);
            long now = tx.now();
            if (refresh != null
                    && policy.path("enabled").asBoolean()
                    && policy.path("valid_until").asLong() <= now)
                throw new CommitPrerequisite(
                        () -> {
                            try {
                                refresh.accept(lease.session());
                            } catch (DurableException unavailable) {
                                if (unavailable.code() != DurableException.Code.UNAVAILABLE)
                                    throw unavailable;
                                // No compatible authority on this host yet. Release the lease
                                // without
                                // consuming the Harness invocation failure budget.
                                throw new DurableException(
                                        DurableException.Code.INCOMPATIBLE,
                                        "Waiting for Control Plane execution authority",
                                        unavailable);
                            }
                        });
            ManagedAccess.authorize(
                    tx,
                    admission.path("owner").asText(),
                    admission.path("actor"),
                    policy,
                    "invoke");
            if (policy.path("collaborative").asBoolean()) {
                var parent = tx.get(ManagedAccess.ROOT);
                var root = parent == null ? tx : tx.scope(parent.asText());
                String run =
                        parent == null ? lease.turnId() : tx.get("platform:rootRunId").asText();
                var limit = root.get(LIMIT + run);
                if (limit != null) {
                    // Account for every child and retry in the same commit as model preparation.
                    if (root.now() >= limit.path("deadline").asLong())
                        throw new SecurityException("Team deadline reached");
                    if (commit.tools().stream().filter(t -> t.name().startsWith("agent__")).count()
                            > limit.path("maxParallel").asInt())
                        throw new SecurityException("Team fan-out exceeds maxParallel");
                    if (modelStarts > 0) {
                        long used = limit.path("used").asLong() + modelStarts;
                        if (used > limit.path("maxModelCalls").asLong())
                            throw new SecurityException("Team model-call budget exhausted");
                        root.put(LIMIT + run, ((ObjectNode) limit.deepCopy()).put("used", used));
                    }
                }
            }
            if (modelStarts > 0) {
                var recorded = tx.get(budget);
                long used = recorded == null ? 0 : recorded.asLong();
                var limits = tx.get("platform:budget-config");
                long maximum =
                        limits == null
                                ? admission.path("maxModelCalls").asLong()
                                : Math.min(
                                        limits.path("maxModelCalls").asLong(),
                                        admission.path("maxModelCalls").asLong());
                if (used + modelStarts > maximum)
                    throw new SecurityException("Run model-call budget exhausted");
                tx.put(budget, DurableJson.value(used + modelStarts));
            }
            for (var call : commit.tools()) {
                var tools = tx.get(ManagedProfileStore.TOOLS);
                var tool = tools == null ? null : tools.get(call.name());
                if (tool == null
                        || !tool.path("route").asText().equals(call.executor())
                        || "DENY".equals(tool.path("permission").asText()))
                    throw new SecurityException("Tool is outside the frozen definition");
                if ("BATCH".equals(tool.path("kind").asText())) {
                    var calls = call.arguments().path("calls");
                    if (!calls.isArray() || calls.isEmpty() || calls.size() > 128)
                        throw new IllegalArgumentException("Batch requires 1..128 calls");
                    for (var leaf : calls) {
                        var allowed = tools.path(leaf.path("name").asText());
                        if (!"ALLOW".equals(allowed.path("permission").asText())
                                || !("MCP".equals(allowed.path("kind").asText())
                                        || "SANDBOX".equals(allowed.path("kind").asText())))
                            throw new SecurityException(
                                    "Batch leaf needs an admitted allow policy");
                    }
                }
                String id =
                        TransactionalSessionBackend.executionId(
                                lease.thread(), lease.turnId(), call.callId());
                var request = new ExecutionRequest(id, lease.thread(), lease.turnId(), call);
                if (!tool.path("binding").asText().equals(call.binding()))
                    throw new DurableException(
                            DurableException.Code.INCOMPATIBLE, "Frozen tool binding differs");
                tx.put(
                        GRANT + id,
                        DurableJson.value(
                                Map.of(
                                        "digest",
                                        DurableJson.hash(request),
                                        "definition",
                                        definition.definitionVersion())));
            }
        };
    }

    @Override
    public void authorizeStart(ExecutionRequest request, Consumer<SessionKey> refreshPolicy) {
        authorizeExecution(request);
        if (!checkStartPolicy(request, true)) {
            refreshPolicy.accept(request.session());
            authorizeExecution(request);
            checkStartPolicy(request, false);
        }
    }

    private boolean checkStartPolicy(ExecutionRequest request, boolean canRefresh) {
        return records.snapshot(
                request.thread().storageKey(),
                tx -> {
                    var admission = tx.get(RUN + request.turnId());
                    var lifecycle = tx.get("platform:lifecycle");
                    if (admission == null
                            || lifecycle != null && !"active".equals(lifecycle.asText()))
                        throw new SecurityException("Session admission is closed");
                    var policy = ManagedAccess.executionPolicy(tx, request.turnId(), admission);
                    long now = tx.now();
                    if (canRefresh
                            && policy.path("enabled").asBoolean()
                            && policy.path("valid_until").asLong() <= now) return false;
                    ManagedAccess.authorize(
                            tx,
                            admission.path("owner").asText(),
                            admission.path("actor"),
                            policy,
                            "invoke");
                    return true;
                });
    }

    @Override
    public void authorizeExecution(ExecutionRequest request) {
        var fact = backend.execution(request.thread(), request.executionId());
        if (!fact.dispatchAttempted()
                || !DurableJson.hash(fact.request()).equals(DurableJson.hash(request)))
            throw new SecurityException("Execution is not the dispatched Durable intent");
        records.snapshot(
                request.thread().storageKey(),
                tx -> {
                    var grant = tx.get(GRANT + request.executionId());
                    if (grant == null
                            || !grant.path("digest").asText().equals(DurableJson.hash(request)))
                        throw new SecurityException("Execution grant missing or changed");
                    return null;
                });
    }
}
