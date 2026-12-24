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
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.ExecutionResult;
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.agentservice.execution.AgentExecution;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.web.server.ResponseStatusException;

/** Root-scoped grants for one approved business operation per specialist Turn. */
final class ManagedTeamWork {
    private static final String QUEUE = "platform-team-issues";
    private static final String PREFIX = "platform:team-decision:";
    private final RecordStore records;
    private final ManagedControlPlane control;
    private final ManagedProfileStore profiles;
    private final ManagedTasks tasks;

    ManagedTeamWork(
            RecordStore records,
            ManagedControlPlane control,
            ManagedProfileStore profiles,
            ManagedTasks tasks) {
        this.records = records;
        this.control = control;
        this.profiles = profiles;
        this.tasks = tasks;
    }

    Object control(
            SessionKey key, JsonNode actor, String operation, JsonNode payload, String requestId) {
        var profile = profiles.get(key);
        if (profile.collaborative() && operation.equals("respondTask")) {
            String child = payload.required("sessionId").asText();
            String run = payload.required("runId").asText();
            String rootRun = payload.required("rootRunId").asText();
            String interaction = payload.required("interactionId").asText();
            if (!payload.required("response").isBoolean())
                throw new IllegalArgumentException("A decision is required");
            var pending =
                    tasks.tree(key, rootRun).tasks().stream()
                            .filter(
                                    t ->
                                            key.sessionId().equals(t.parentId())
                                                    && t.sessionId().equals(child)
                                                    && t.runId().equals(run))
                            .flatMap(t -> t.pending().stream())
                            .filter(
                                    i ->
                                            i.id().equals(interaction)
                                                    && "confirmation".equals(i.kind()))
                            .findFirst()
                            .orElseThrow(
                                    () ->
                                            new DurableException(
                                                    DurableException.Code.CONFLICT,
                                                    "Decision no longer pending"));
            if (!pending.call().path("name").asText().equals("team_create_issue"))
                throw new SecurityException("Unexpected team tool");
            records.transaction(
                    ManagedTasks.scope(key),
                    tx -> {
                        SessionSharing.role(tx, profile, actor, "approve");
                        var origin = tx.get(TurnAdmissions.RUN + rootRun).required("actor");
                        SessionSharing.role(tx, profile, origin, "invoke");
                        String part = PREFIX + child;
                        var prior = tx.get(part);
                        String command = DurableJson.hash(List.of(requestId, payload, actor));
                        if (prior != null) {
                            if (!command.equals(prior.path("command").asText()))
                                throw new DurableException(
                                        DurableException.Code.CONFLICT,
                                        "Decision already submitted");
                            return null;
                        }
                        ObjectNode entry =
                                (ObjectNode)
                                        DurableJson.value(
                                                Map.of(
                                                        "command",
                                                        command,
                                                        "interactionId",
                                                        interaction,
                                                        "sessionId",
                                                        child,
                                                        "runId",
                                                        run,
                                                        "rootRunId",
                                                        rootRun,
                                                        "approver",
                                                        actor,
                                                        "initiator",
                                                        origin,
                                                        "at",
                                                        tx.now(),
                                                        "arguments",
                                                        pending.call().required("arguments"),
                                                        "approved",
                                                        payload.get("response")));
                        entry.put(
                                "state",
                                payload.get("response").asBoolean() ? "APPROVED" : "DENIED");
                        entry.put("revision", 1)
                                .put("expiresAt", tx.now() + approvalWindow(profile));
                        tx.put(part, entry);
                        return null;
                    });
        }
        return tasks.control(key, operation, payload, requestId);
    }

    Object audit(ManagedProfile profile, JsonNode actor) {
        if (!profile.resolved().path("teamwork").asBoolean() || actor.has("connection"))
            throw new SecurityException("Team required");
        var audit =
                records.snapshot(
                        SessionSharing.scope(profile),
                        tx -> {
                            SessionSharing.role(tx, profile, actor, "approve");
                            var entries = new ArrayList<ObjectNode>();
                            String after = null;
                            while (true) {
                                var page = tx.parts(PREFIX, after, 100);
                                for (var part : page) {
                                    after = part.key();
                                    var value = (ObjectNode) part.value().deepCopy();
                                    for (String k : List.of("approver", "initiator"))
                                        value.put(k, value.path(k).path("user").asText());
                                    value.remove(List.of("command", "request"));
                                    var limit =
                                            tx.get(
                                                    TurnAdmissions.LIMIT
                                                            + value.path("rootRunId").asText());
                                    if (limit != null) value.set("budget", limit.deepCopy());
                                    entries.add(value);
                                }
                                if (page.size() < 100) break;
                            }
                            return entries;
                        });
        // Read the counters after releasing the platform transaction. Repeated
        // audit entries in the same tree should see the same execution snapshot.
        var totals = new HashMap<String, Long>();
        for (var value : audit) {
            if (value.path("budget") instanceof ObjectNode budget) {
                String run = value.required("rootRunId").asText();
                budget.put(
                        "used",
                        totals.computeIfAbsent(
                                run, id -> tasks.modelCalls(profile.session().key(), id)));
            }
        }
        return audit;
    }

    private static long approvalWindow(ManagedProfile profile) {
        return profile.resolved().path("teamLimits").path("approvalSeconds").asLong(1800) * 1000;
    }

    private static ObjectNode decision(RecordStore.Transaction tx, String part) {
        var v = tx.get(part);
        if (v == null || !v.path("approved").asBoolean())
            throw new SecurityException("An approved operation is required");
        return v.deepCopy();
    }

    private static void queue(
            RecordStore.Transaction tx, ManagedProfile root, String part, ObjectNode entry) {
        entry.put("state", "QUEUED");
        tx.put(part, entry);
        tx.schedule(
                QUEUE,
                part,
                tx.now() + root.resolved().path("teamLimits").path("reviewSeconds").asLong() * 1000,
                DurableJson.value(root.session().key()));
    }

    ExecutionResult issue(ExecutionRequest request, String action) {
        var child = request.session();
        var profile = profiles.get(child);
        if (!profile.collaborative()
                || profile.tool(request.call().name()).kind() != ManagedProfile.Kind.ISSUE
                || !List.of("start", "query", "cancel").contains(action))
            throw new SecurityException("Invalid team execution");
        var key =
                records.snapshot(
                        child.storageKey(),
                        tx -> DurableJson.convert(tx.get("platform:parent"), SessionKey.class));
        var parent = profiles.get(key);
        String part = PREFIX + child.sessionId();
        var entry =
                records.transaction(
                        ManagedTasks.scope(key),
                        tx -> {
                            var v = decision(tx, part);
                            if (!request.turnId().equals(v.path("runId").asText())
                                    || !DurableJson.hash(v.path("arguments"))
                                            .equals(DurableJson.hash(request.call().arguments()))
                                    || v.has("executionId")
                                            && !request.executionId()
                                                    .equals(v.path("executionId").asText()))
                                throw new SecurityException("Execution outside decision");
                            if ("cancel".equals(action)
                                    && (!v.has("dispatchedAt")
                                            || "QUEUED".equals(v.path("state").asText()))) {
                                v.put("state", "CANCELLED");
                                tx.put(part, v);
                                tx.schedule(QUEUE, part, -1, null);
                            } else if ("start".equals(action)
                                    && v.path("state").asText().equals("APPROVED")) {
                                v.put("executionId", request.executionId());
                                v.set("request", DurableJson.value(request));
                                queue(tx, parent, part, v);
                            }
                            return v;
                        });
        if (entry.path("state").asText().equals("APPROVED"))
            return new ExecutionResult(ExecutionState.NOT_FOUND, null, null, null);
        if (entry.path("state").asText().equals("CANCELLED"))
            return new ExecutionResult(ExecutionState.CANCELLED, null, null, null);
        if (entry.path("state").asText().equals("UNKNOWN"))
            entry = lookup(parent, part, entry, false);
        if (entry.has("issueId"))
            return new ExecutionResult(
                    ExecutionState.SUCCEEDED,
                    entry.path("issueId").asText(),
                    entry.required("evidence"),
                    null);
        return new ExecutionResult(ExecutionState.RUNNING, request.executionId(), null, null);
    }

    void tick(AgentExecution runtime, TurnAdmissions admissions, Consumer<SessionKey> refresh) {
        for (String queue : List.of(TurnAdmissions.DEADLINES, QUEUE)) {
            for (var work : records.ready(queue, 16)) {
                try {
                    var root = DurableJson.convert(work.value(), SessionKey.class);
                    if (queue.equals(QUEUE)) {
                        dispatch(root, work, runtime, admissions, refresh);
                    } else {
                        if (!runtime.turn(root, work.workId()).status().terminal())
                            runtime.command(
                                    root, work.workId(), "cancel", "deadline:" + work.workId());
                        for (var child : tasks.tree(root, work.workId()).tasks()) {
                            if (child.parentId() == null) continue;
                            var branch = new SessionKey(root.namespace(), child.sessionId());
                            if (!runtime.turn(branch, child.runId()).status().terminal())
                                runtime.command(
                                        branch,
                                        child.runId(),
                                        "cancel",
                                        "deadline:" + child.runId());
                        }
                        records.transaction(
                                work.scope(),
                                tx -> {
                                    tx.schedule(queue, work.workId(), -1, null);
                                    return null;
                                });
                    }
                } catch (RuntimeException e) {
                    System.getLogger(getClass().getName())
                            .log(
                                    System.Logger.Level.WARNING,
                                    "Team maintenance deferred: " + work.workId(),
                                    e);
                    records.transaction(
                            work.scope(),
                            tx -> {
                                // Avoid reviving a completed dispatch after another replica took
                                // it.
                                var value = tx.get(work.workId());
                                if (!QUEUE.equals(queue)
                                        || value != null
                                                && "QUEUED".equals(value.path("state").asText()))
                                    tx.schedule(
                                            queue, work.workId(), tx.now() + 3000, work.value());
                                return null;
                            });
                }
            }
        }
    }

    private void dispatch(
            SessionKey key,
            RecordStore.Work work,
            AgentExecution runtime,
            TurnAdmissions admissions,
            Consumer<SessionKey> refresh) {
        String part = work.workId();
        var root = profiles.get(key);
        var before = records.snapshot(work.scope(), tx -> decision(tx, part));
        if (!"QUEUED".equals(before.path("state").asText())) return;
        var req = DurableJson.convert(before.required("request"), ExecutionRequest.class);
        boolean authorized;
        try {
            admissions.authorizeStart(req, refresh);
            for (String participant : List.of("initiator", "approver"))
                control.account("userId", before.path(participant).required("user").asText(), null);
            authorized = true;
        } catch (SecurityException revoked) {
            authorized = false;
        }
        final boolean active = authorized;
        boolean closed =
                runtime.turn(key, before.path("rootRunId").asText()).status().terminal()
                        || runtime.turn(req.session(), req.turnId()).status().terminal();
        var entry =
                records.transaction(
                        work.scope(),
                        tx -> {
                            var v = decision(tx, part);
                            if (!"QUEUED".equals(v.path("state").asText())
                                    || !before.path("revision").equals(v.path("revision")))
                                return null;
                            tx.schedule(QUEUE, part, -1, null);
                            var limits =
                                    tx.get(TurnAdmissions.LIMIT + v.path("rootRunId").asText());
                            if (closed
                                    || limits != null
                                            && tx.now() >= limits.path("deadline").asLong()) {
                                tx.put(part, v.put("state", "CANCELLED"));
                                return null;
                            }
                            try {
                                if (!active || tx.now() >= v.path("expiresAt").asLong())
                                    throw new SecurityException("Authorization expired");
                                SessionSharing.role(tx, root, v.get("initiator"), "invoke");
                                SessionSharing.role(tx, root, v.get("approver"), "approve");
                            } catch (SecurityException revoked) {
                                tx.put(part, v.put("state", "REAUTH_REQUIRED"));
                                return null;
                            }
                            // Commit the uncertainty before the remote write. Recovery can only
                            // query.
                            v.put("state", "UNKNOWN").put("dispatchedAt", tx.now());
                            tx.put(part, v);
                            return v;
                        });
        if (entry != null) {
            try {
                provider(root, entry, "start");
            } catch (IllegalStateException | ResponseStatusException lost) {
                System.getLogger(getClass().getName())
                        .log(System.Logger.Level.WARNING, "Verify issue " + req.executionId());
            }
        }
    }

    private JsonNode provider(ManagedProfile root, JsonNode entry, String action) {
        var args = entry.required("arguments");
        var grant = profiles.policy(root.session().key());
        return control.issue(
                root.session().key().sessionId(),
                DurableJson.value(
                        Map.of(
                                "tenant",
                                root.tenant(),
                                "scope",
                                grant.path("revision_policy").asBoolean()
                                        ? grant.required("scope_id").asText()
                                        : "",
                                "owner",
                                root.owner(),
                                "actor",
                                entry.path("initiator").path("user").asText(),
                                "approver",
                                entry.path("approver").path("user").asText(),
                                "executionId",
                                entry.required("executionId").asText(),
                                "action",
                                action,
                                "title",
                                args.required("title").asText(),
                                "description",
                                args.required("description").asText())));
    }

    private ObjectNode lookup(
            ManagedProfile root, String part, ObjectNode entry, boolean explicit) {
        JsonNode result;
        try {
            result = provider(root, entry, "query");
        } catch (IllegalStateException | ResponseStatusException unavailable) {
            if (explicit) throw unavailable;
            return entry;
        }
        String source =
                root.session().key().sessionId() + "/" + entry.required("executionId").asText();
        boolean found = result.path("found").asBoolean();
        if (found
                && (!source.equals(result.path("sourceRef").asText())
                        || result.path("issueId").asText().isBlank()))
            throw new SecurityException("Receipt does not match execution");
        return records.transaction(
                ManagedTasks.scope(root.session().key()),
                tx -> {
                    var v = decision(tx, part);
                    if (v.has("issueId") || !v.path("revision").equals(entry.path("revision")))
                        return v;
                    if (found) {
                        v.put("issueId", result.required("issueId").asText())
                                .put("state", "CONFIRMED")
                                .put("confirmedAt", tx.now());
                        v.set("evidence", result);
                    } else if (tx.now() >= v.path("dispatchedAt").asLong() + 15000) {
                        v.put("state", "NOT_FOUND").put("checkedAt", tx.now());
                    }
                    tx.put(part, v);
                    return v;
                });
    }

    Object recover(SessionKey key, JsonNode actor, String op, JsonNode payload) {
        var root = profiles.get(key);
        if (!root.resolved().path("teamwork").asBoolean() || actor.has("connection"))
            throw new SecurityException("Team login required");
        String part = PREFIX + payload.required("sessionId").asText();
        var entry =
                records.snapshot(
                        ManagedTasks.scope(key),
                        tx -> {
                            SessionSharing.role(tx, root, actor, "approve");
                            var v = decision(tx, part);
                            for (String k :
                                    List.of("rootRunId", "runId", "executionId", "revision"))
                                if (!v.required(k).asText().equals(payload.required(k).asText()))
                                    throw new SecurityException("Decision changed");
                            return v;
                        });
        if (List.of("UNKNOWN", "NOT_FOUND").contains(entry.path("state").asText()))
            entry = lookup(root, part, entry, true);
        if (op.equals("reauthorizeTask") && !entry.has("issueId")) {
            int expected = entry.path("revision").asInt();
            entry =
                    records.transaction(
                            ManagedTasks.scope(key),
                            tx -> {
                                var v = decision(tx, part);
                                if (!List.of("REAUTH_REQUIRED", "NOT_FOUND")
                                                .contains(v.path("state").asText())
                                        || v.path("revision").asInt() != expected)
                                    throw new DurableException(
                                            DurableException.Code.CONFLICT, "Decision changed");
                                SessionSharing.role(tx, root, actor, "approve");
                                SessionSharing.role(tx, root, v.required("initiator"), "invoke");
                                v.withArray("history")
                                        .add(
                                                DurableJson.value(
                                                        Map.of(
                                                                "revision",
                                                                expected,
                                                                "approver",
                                                                v.path("approver").path("user"),
                                                                "at",
                                                                v.path("at"),
                                                                "reason",
                                                                v.path("state"))));
                                v.set("approver", actor);
                                v.put("revision", expected + 1)
                                        .put("at", tx.now())
                                        .put("expiresAt", tx.now() + approvalWindow(root));
                                queue(tx, root, part, v);
                                return v;
                            });
        }
        return Map.of("state", entry.path("state"), "revision", entry.path("revision"));
    }

    Object retry(
            SessionKey key,
            JsonNode actor,
            JsonNode payload,
            TurnAdmissions admissions,
            Consumer<SessionKey> refresh) {
        var root = profiles.get(key);
        if (!root.resolved().path("teamwork").asBoolean()
                || actor.has("connection")
                || !root.owner().equals(actor.path("user").asText()))
            throw new SecurityException("Team owner required");
        String run = payload.required("rootRunId").asText();
        String source = payload.required("runId").asText();
        var tree = tasks.tree(key, run);
        if (tree.tasks().stream()
                .noneMatch(t -> t.parentId() == null && "SUCCEEDED".equals(t.status())))
            throw new DurableException(
                    DurableException.Code.CONFLICT,
                    "Retry after the router has summarized the original attempt");
        var task =
                tree.tasks().stream()
                        .filter(
                                t ->
                                        key.sessionId().equals(t.parentId())
                                                && t.sessionId()
                                                        .equals(
                                                                payload.required("sessionId")
                                                                        .asText())
                                                && source.equals(t.runId())
                                                && "FAILED".equals(t.status()))
                        .findFirst()
                        .orElseThrow(() -> new SecurityException("Failed branch required"));
        var child = new SessionKey(key.namespace(), task.sessionId());
        if (!profiles.get(child).tools().isEmpty())
            throw new SecurityException("Only read-only branches may retry");
        String id = "retry:" + DurableJson.hash(List.of(child, source));
        var prior =
                records.snapshot(
                        ManagedTasks.scope(child), tx -> tx.get(TurnAdmissions.RUN + source));
        long used = tasks.modelCalls(key, run);
        records.transaction(
                ManagedTasks.scope(key),
                tx -> {
                    var limits = tx.get(TurnAdmissions.LIMIT + run);
                    if (limits == null
                            || limits.path("deadline").asLong() <= tx.now()
                            || used >= limits.path("maxModelCalls").asLong())
                        throw new DurableException(
                                DurableException.Code.CONFLICT, "Team budget or deadline reached");
                    SessionSharing.role(tx, root, prior.required("actor"), "invoke");
                    return null;
                });
        refresh.accept(child);
        tasks.retryEdge(key, run, child, task.worker(), id);
        return admissions.submit(
                child,
                id,
                prior.required("input"),
                prior.required("actor"),
                prior.required("maxModelCalls").asLong());
    }
}
