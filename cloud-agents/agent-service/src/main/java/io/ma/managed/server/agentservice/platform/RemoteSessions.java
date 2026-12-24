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
import io.agentscope.durable.DurableTypes.ExecutionState;
import io.agentscope.durable.DurableTypes.Interaction;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.ToolCall;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.TurnView;
import io.agentscope.durable.store.RecordStore;
import io.ma.managed.server.agentservice.execution.AgentExecution;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.agentservice.execution.remote.RuntimeClient;
import io.ma.managed.server.agentservice.execution.remote.RuntimeProjection;
import io.ma.managed.server.durable.ManagedAccess;
import io.ma.managed.server.durable.ManagedActivity;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.core.env.Environment;

/** The platform owns admission, grants and resources. The independent Runtime owns every Turn. */
final class RemoteSessions implements AgentExecution, TurnAdmissions {
    private static final String BINDING = "platform:runtime-binding";
    private static final String GRANT = "platform:remote-grant";
    private static final String WATCH = "platform:remote-watch";
    private static final String RECEIPTS = "platform-runtime-receipts";
    private static final String QUEUE = "platform-remote-maintenance";
    private final RecordStore records;
    private final ManagedProfileStore profiles;
    private final ManagedControlPlane control;
    private final RuntimeClient client;
    private final ManagedChildren children;
    static final String HARNESS = "pi";
    static final String HARNESS_VERSION = "1.10.0";
    private final String hands;
    private final boolean draining;

    RemoteSessions(
            RecordStore records,
            ManagedProfileStore profiles,
            ManagedControlPlane control,
            Environment env) {
        this.records = records;
        this.profiles = profiles;
        this.control = control;
        client =
                new RuntimeClient(
                        URI.create(env.getRequiredProperty("MANAGED_AGENTS_RUNTIME_URL")),
                        env.getRequiredProperty("MANAGED_AGENTS_RUNTIME_KEY"));
        for (String key :
                List.of("MANAGED_AGENTS_RUNTIME_HARNESS", "MANAGED_AGENTS_RUNTIME_HARNESSES")) {
            if (!HARNESS.equals(env.getProperty(key, HARNESS)))
                throw new IllegalArgumentException(key + " must be pi for Cloud Agents");
        }
        draining =
                switch (env.getProperty("MANAGED_AGENTS_RUNTIME_ADMISSION", "active")) {
                    case "active" -> false;
                    case "drain" -> true;
                    default ->
                            throw new IllegalArgumentException(
                                    "MANAGED_AGENTS_RUNTIME_ADMISSION must be active or drain");
                };
        hands = env.getProperty("MANAGED_AGENTS_RUNTIME_HANDS", "managed-tools");
        if (hands.isBlank()) throw new IllegalArgumentException("Missing execution target");
        children = new ManagedChildren(this, records, profiles, this);
    }

    private void requireAdmissionOpen() {
        if (draining) {
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Cloud Agents is draining accepted work");
        }
    }

    @Override
    public void checkNewSession(ManagedProfile profile) {
        requireAdmissionOpen();
        validatePublication(profile.resolved().required("agentSnapshot"));
        RuntimeDefinition.checkModel(profile, HARNESS);
    }

    static void validatePublication(JsonNode snapshot) {
        if (!HARNESS.equals(snapshot.path("harness").asText(HARNESS))
                || !HARNESS_VERSION.equals(
                        snapshot.path("harnessVersion").asText(HARNESS_VERSION))) {
            throw new IllegalArgumentException(
                    "Republish this Agent with managed Pi "
                            + HARNESS_VERSION
                            + " before creating a session");
        }
    }

    private static void requireCurrentEngine(JsonNode spec) {
        if (!HARNESS.equals(spec.path("harness").asText())
                || !HARNESS_VERSION.equals(spec.path("harnessVersion").asText())) {
            throw new DurableException(
                    DurableException.Code.CONFLICT,
                    "This session is draining. Start a new session on the current managed Pi"
                            + " revision.");
        }
    }

    private JsonNode binding(ManagedProfile p) {
        return records.transaction(
                p.session().key().storageKey(),
                tx -> {
                    // Reconstitute the original definition byte-for-byte, including pre-Pi
                    // bindings.
                    var current = tx.get(BINDING);
                    if (current != null) return current;
                    validatePublication(p.resolved().required("agentSnapshot"));
                    RuntimeDefinition.checkModel(p, HARNESS);
                    var spec =
                            object().put("harness", HARNESS)
                                    .put("harnessVersion", HARNESS_VERSION)
                                    .put("hands", hands);
                    spec.set(
                            "resources",
                            RuntimeDefinition.manifest(p)
                                    .put("harness", HARNESS)
                                    .put("harnessVersion", HARNESS_VERSION));
                    tx.put(BINDING, spec);
                    return spec;
                });
    }

    @Override
    public void bind(ManagedProfile p) {
        client.call(p, "create", Map.of("definition", RuntimeDefinition.freeze(p, binding(p))));
        sync(p);
    }

    private static ObjectNode object() {
        return (ObjectNode) DurableJson.value(Map.of());
    }

    // Issue the generation with the policy read. Send after commit and reuse it on retry.
    private JsonNode sync(ManagedProfile p) {
        var key = p.session().key();
        var grant =
                records.transaction(
                        key.storageKey(),
                        tx -> {
                            var thread =
                                    tx.scope(ManagedProfileStore.primaryThread(key).storageKey());
                            var policy = ManagedProfileStore.currentPolicy(thread);
                            long until =
                                    policy.path("execution_until")
                                            .asLong(policy.path("valid_until").asLong());
                            var lifecycle = thread.get("platform:lifecycle");
                            boolean allowed =
                                    lifecycle == null || "active".equals(lifecycle.asText());
                            try {
                                ManagedAccess.checkAccount(thread, p.owner());
                                ManagedAccess.authorize(
                                        p.owner(),
                                        DurableJson.value(
                                                Map.of(
                                                        "user",
                                                        p.owner(),
                                                        "internal",
                                                        false,
                                                        "key_hash",
                                                        "")),
                                        ((ObjectNode) policy.deepCopy())
                                                .put("valid_until", Long.MAX_VALUE),
                                        "invoke",
                                        tx.now());
                            } catch (SecurityException revoked) {
                                allowed = false;
                            }
                            var old = tx.get(GRANT);
                            if (old != null
                                    && old.path("allowed").asBoolean() == allowed
                                    && old.path("until").asLong() == until) return old;
                            var next =
                                    object().put(
                                                    "generation",
                                                    old == null
                                                            ? 1
                                                            : old.path("generation").asLong() + 1)
                                            .put("allowed", allowed)
                                            .put("until", until);
                            tx.put(GRANT, next);
                            return next;
                        });
        var sent = client.call(p, "grant", grant);
        if (sent.path("generation").asLong() != grant.path("generation").asLong())
            throw new DurableException(
                    DurableException.Code.CONFLICT, "Superseded execution grant");
        return grant;
    }

    // Schedule before POST. If the receipt is lost an active Turn still has an observer.
    // An idle observation cannot remove a concurrent submit (different watch identity).
    private void schedule(SessionKey key) {
        records.transaction(
                key.storageKey(),
                tx -> {
                    var watch =
                            object().put("id", UUID.randomUUID().toString())
                                    .put("created", tx.now());
                    watch.set("key", DurableJson.value(key));
                    tx.put(WATCH, watch);
                    tx.schedule(QUEUE, "poll", tx.now(), watch);
                    return null;
                });
    }

    // A lost HTTP response must not lose the activity index or issue a second submission.
    private void reconcileReceipts() {
        for (var work : records.ready(RECEIPTS, 64)) {
            var data = work.value();
            var key = DurableJson.convert(data.required("session"), SessionKey.class);
            try {
                var known =
                        admission(
                                ManagedProfileStore.primaryThread(key),
                                data.required("request").asText());
                if (known.isPresent()) {
                    if (!known.get().turnId().equals(work.workId()))
                        throw new SecurityException("Unexpected Turn identity");
                    confirm(key, work.workId());
                    continue;
                }
            } catch (RuntimeException unavailable) {
                // A failed lookup cannot tell us whether the command was accepted.
                deferReceipt(work.scope(), work.workId(), data, false);
                continue;
            }
            deferReceipt(work.scope(), work.workId(), data, true);
        }
    }

    private void deferReceipt(String scope, String id, JsonNode data, boolean checked) {
        records.transaction(
                scope,
                tx -> {
                    var prior =
                            tx.get(TurnAdmissions.commandPart(data.required("request").asText()));
                    if (prior == null || prior.has("result")) return null;
                    var expired = checked && tx.now() - data.required("at").asLong() > 60000;
                    tx.schedule(RECEIPTS, id, expired ? -1 : tx.now() + 3000, data);
                    return null;
                });
    }

    void tick() {
        reconcileReceipts();
        for (var work : records.ready(QUEUE, 32)) {
            var key = DurableJson.convert(work.value().required("key"), SessionKey.class);
            var claim =
                    records.transaction(
                            work.scope(),
                            tx -> {
                                if (!work.value().equals(tx.get(WATCH))) return null;
                                var next =
                                        ((ObjectNode) work.value().deepCopy())
                                                .put("id", UUID.randomUUID().toString());
                                tx.put(WATCH, next);
                                tx.schedule(QUEUE, work.workId(), tx.now() + 60000, next);
                                return next;
                            });
            if (claim == null) continue;
            boolean active = true;
            long delay = 3000;
            try {
                var p = profiles.get(key);
                var grant = sync(p);
                var pending = client.call(p, "pending", Map.of());
                active = pending.required("active").asBoolean();
                var revokedTurns = new HashSet<String>();
                // An individual participant may have been removed while the owner remains active.
                for (var run : pending.required("activeTurns")) {
                    try {
                        authorizeRun(p, run.asText());
                    } catch (SecurityException revoked) {
                        revokedTurns.add(run.asText());
                        command(key, run.asText(), "cancel", "revoked-" + run.asText());
                    }
                }
                boolean runnable =
                        grant.path("allowed").asBoolean()
                                && grant.path("until").asLong() > System.currentTimeMillis();
                for (var item : pending.path("cancellationChecks")) {
                    if (!runnable || revokedTurns.contains(item.required("turnId").asText()))
                        confirmChildCancellation(p, item);
                }
                if (runnable)
                    for (var item : pending.required("callbacks")) {
                        if (revokedTurns.contains(item.required("turnId").asText())) continue;
                        try {
                            callback(p, item);
                        } catch (SecurityException revoked) {
                            var id = item.required("turnId").asText();
                            command(key, id, "cancel", "revoked-" + id);
                        }
                    }
                delay = 1000;
            } catch (RuntimeException retry) {
                System.getLogger(getClass().getName())
                        .log(
                                System.Logger.Level.WARNING,
                                "Remote execution reconciliation pending for "
                                        + key.sessionId()
                                        + ": "
                                        + retry.getClass().getSimpleName());
            }
            long next = delay;
            boolean idle = !active;
            records.transaction(
                    work.scope(),
                    tx -> {
                        if (!claim.equals(tx.get(WATCH))) return null;
                        // Past the signing window an unanswered submit cannot be newly accepted.
                        boolean finished =
                                idle && tx.now() - claim.required("created").asLong() > 60000;
                        tx.schedule(QUEUE, work.workId(), finished ? -1 : tx.now() + next, claim);
                        return null;
                    });
        }
    }

    private void confirmChildCancellation(ManagedProfile profile, JsonNode item) {
        String run = item.required("turnId").asText();
        String execution = item.required("executionId").asText();
        var target = children.cancellationTarget(profile.session().key(), run, execution);
        if (target.isEmpty()) return;
        try {
            client.call(
                    profile,
                    "control",
                    Map.of(
                            "requestId",
                            "verify-cancel:" + execution,
                            "action",
                            "confirmChildCancellation",
                            "turnId",
                            run,
                            "executionId",
                            execution,
                            "childSessionId",
                            target.get().sessionId()));
        } catch (DurableException pending) {
            if (pending.code() != DurableException.Code.CONFLICT) throw pending;
        }
    }

    private void callback(ManagedProfile p, JsonNode call) {
        var run = call.required("turnId").asText();
        authorizeRun(p, run);
        if (RuntimeDefinition.READ.equals(call.required("name").asText())) {
            var file = RuntimeDefinition.read(p, call.required("args").required("path").asText());
            respond(p, call, "resource:", file, false);
            return;
        }
        var tool = p.tool(call.required("name").asText());
        if (tool.kind() == ManagedProfile.Kind.REVIEW) {
            respond(p, call, "review:", DurableJson.value(Map.of("approved", true)), false);
            return;
        }
        if (tool.kind() == ManagedProfile.Kind.CHILD) {
            String name = call.required("name").asText();
            var key = p.session().key();
            var request =
                    new ExecutionRequest(
                            call.required("executionId").asText(),
                            ManagedProfileStore.primaryThread(key),
                            run,
                            new ToolCall(
                                    call.required("callId").asText(),
                                    "platform",
                                    name,
                                    call.required("args"),
                                    p.binding(name, "platform").digest()));
            var result =
                    call.path("cancel").asBoolean()
                            ? children.cancel(request, null)
                            : children.startExecution(request);
            if (result.state().terminal())
                respond(
                        p,
                        call,
                        "child:",
                        result.result() == null
                                ? DurableJson.value("Child execution failed")
                                : result.result(),
                        result.state() != ExecutionState.SUCCEEDED);
            return;
        }
        if (tool.kind() != ManagedProfile.Kind.MEMORY
                || tool.permission() == ManagedProfile.Permission.DENY)
            throw new SecurityException("Unexpected callback");
        var args = call.required("args");
        boolean admitted = false;
        for (var mount : tool.target().required("mounts"))
            if (mount.required("storeId").equals(args.path("storeId"))) admitted = true;
        if (!admitted) throw new SecurityException("Unbound memory store");
        String execution = call.required("executionId").asText();
        String env = p.resolved().path("environment").path("id").asText();
        var effect =
                object().put("session", p.session().key().storageKey())
                        .put("executionId", execution);
        effect.set("arguments", args);
        var result = control.memory(p.owner(), env, effect.put("action", "query"));
        if ("NOT_FOUND".equals(result.path("state").asText()))
            result = control.memory(p.owner(), env, effect.put("action", "start"));
        String status = result.required("state").asText();
        if (!List.of("SUCCEEDED", "FAILED", "CANCELLED").contains(status)) return;
        respond(
                p,
                call,
                "memory:",
                result.has("result")
                        ? result.get("result")
                        : DurableJson.value("Memory operation failed"),
                !"SUCCEEDED".equals(status));
    }

    private void respond(
            ManagedProfile p, JsonNode call, String prefix, JsonNode result, boolean failed) {
        var reply =
                object().put("action", "respond")
                        .put("requestId", prefix + call.required("executionId").asText())
                        .put("turnId", call.required("turnId").asText())
                        .put("interactionId", call.required("interactionId").asText())
                        .put("failed", failed);
        reply.set("result", result);
        client.call(p, "control", reply);
    }

    void authorizeTool(ExecutionRequest execution) {
        var key = execution.session();
        var profile = profiles.get(key);
        var engine = records.snapshot(key.storageKey(), tx -> tx.get(BINDING));
        if (engine == null || engine.path("hands").asText("").isBlank())
            throw new SecurityException("Missing Hands binding");
        var call = execution.call();
        var tool = profile.tool(call.name());
        if (!"hands".equals(tool.route()) || tool.kind() == ManagedProfile.Kind.BATCH)
            throw new SecurityException("Unsupported Hands binding");
        profile.binding(call.name(), "hands").verify(execution);
        authorizeRun(profile, execution.turnId());
        var grant = sync(profile);
        if (!grant.path("allowed").asBoolean()) throw new SecurityException("Execution revoked");
        var result =
                client.call(
                        profile,
                        "authorizeTool",
                        Map.of(
                                "threadId",
                                execution.thread().threadId(),
                                "turnId",
                                execution.turnId(),
                                "executionId",
                                execution.executionId(),
                                "callId",
                                call.callId(),
                                "name",
                                call.name(),
                                "target",
                                engine.required("hands"),
                                "args",
                                call.arguments()));
        switch (result.required("status").asText()) {
            case "allowed" -> {}
            case "deferred" ->
                    throw new DurableException(
                            DurableException.Code.UNAVAILABLE, "Execution suspended");
            default -> throw new SecurityException("Tool execution not authorized");
        }
    }

    @Override
    public JsonNode resources(ManagedProfile profile) {
        return binding(profile).required("resources");
    }

    JsonNode snapshot(ManagedProfile p) {
        return RuntimeProjection.snapshot(
                client.call(p, "snapshot", Map.of("includeMessages", true)));
    }

    @Override
    public JsonNode request(SessionKey key, String op, JsonNode payload, String requestId) {
        var p = profiles.get(key);
        var data = object();
        switch (op) {
            case "configurePlacement", "importContext" -> {
                var command = (ObjectNode) payload.deepCopy();
                return client.call(p, op, command.put("requestId", requestId));
            }
            case "device", "placement", "exportContext" -> {
                return client.call(p, op, payload);
            }
            case "checkpoints" -> {
                var page = client.call(p, "checkpoints", payload);
                var items = page.required("items");
                for (var item : items) {
                    var meta = (ObjectNode) item;
                    meta.put("position", item.required("position").asText());
                    meta.put("headPosition", page.required("headPosition").asText());
                }
                return items;
            }
            case "restore" -> {
                var command = (ObjectNode) payload.deepCopy();
                return client.call(p, "restore", command.put("requestId", requestId));
            }
            case "history", "jobs" -> {
                return client.call(p, op, payload);
            }
            case "evaluation" -> {
                String id = payload.required("runId").asText();
                var graph = client.call(p, "graph", Map.of("turnId", id));
                if (!"succeeded".equals(graph.path("status").asText()))
                    throw new IllegalArgumentException("Only completed runs can be exported");
                var trace =
                        object().put("schemaVersion", "1")
                                .put("sessionId", key.sessionId())
                                .put("runId", id);
                trace.set("input", graph.required("input"));
                trace.set("expectedOutput", graph.required("output"));
                trace.set("operations", graph.required("operations"));
                return trace;
            }
            case "cancelBatch" -> {
                data.set("turnIds", payload.required("runIds"));
                if (payload.hasNonNull("threadId")) data.set("threadId", payload.get("threadId"));
                return client.call(p, op, data.put("requestId", requestId));
            }
            case "runs" -> {
                var source = client.call(p, "runs", payload);
                var page = object();
                var items = page.putArray("items");
                for (var row : source.required("items")) items.add(RuntimeProjection.run(row));
                page.set(
                        "cursor",
                        source.path("cursor").isMissingNode() ? null : source.get("cursor"));
                return page;
            }
            case "interactions" -> {
                return DurableJson.value(interactions(key, payload.required("runId").asText()));
            }
            case "snapshot" -> {
                if (payload.hasNonNull("windowSize"))
                    return RuntimeProjection.snapshot(
                            client.call(
                                    p,
                                    "snapshot",
                                    Map.of(
                                            "includeMessages",
                                            true,
                                            "windowSize",
                                            payload.required("windowSize").asInt())));
                return snapshot(p);
            }
            case "run" -> {
                return RuntimeProjection.run(
                        client.call(p, "graph", Map.of("turnId", payload.required("runId"))));
            }
            case "events" -> {
                return RuntimeProjection.events(client.call(p, "events", payload));
            }
            case "usage" -> {
                // A platform run spans all Runtime leases for the same Turn.
                var filter = object();
                if (payload.hasNonNull("runId")) filter.set("turnId", payload.get("runId"));
                if (p.resolved().path("teamwork").asBoolean()) filter.put("includeChildren", true);
                var usage = client.call(p, "usage", filter);
                var view = object();
                view.setAll((ObjectNode) usage);
                view.set("modelCalls", usage.required("modelAttempts"));
                return view;
            }
            case "capabilities" -> {
                return DurableJson.value(
                        Map.of(
                                "commands",
                                List.of(
                                        "submit",
                                        "cancel",
                                        "steer",
                                        "convertQueuedToSteer",
                                        "jobs",
                                        "evaluation",
                                        "placement",
                                        "configurePlacement",
                                        "importContext",
                                        "exportContext",
                                        "editQueued",
                                        "withdrawQueued",
                                        "inject",
                                        "cancelBatch",
                                        "signal",
                                        "withdraw",
                                        "respond",
                                        "pause",
                                        "resume"),
                                "checkpoints",
                                true,
                                "restore",
                                true,
                                "fork",
                                true,
                                "files",
                                true,
                                "artifacts",
                                true,
                                "webhooks",
                                false));
            }
            case "receipt" -> {
                var receipt =
                        client.call(
                                p, "receipt", Map.of("requestId", payload.required("requestId")));
                if (!receipt.path("found").asBoolean()) return object().put("status", "unknown");
                var result = receipt.required("result");
                return object().put("status", "applied")
                        .set(
                                "result",
                                object().put("runId", result.required("turnId").asText())
                                        .put("requestId", result.required("requestId").asText()));
            }
            case "convertQueuedToSteer" -> {
                data.put("turnId", payload.required("targetRunId").asText())
                        .put("action", "steer")
                        .put("sourceTurnId", payload.required("sourceRunId").asText())
                        .set("expectedInputRevision", payload.required("expectedInputRevision"));
            }
            case "steer",
                    "cancel",
                    "pause",
                    "resume",
                    "respond",
                    "signal",
                    "withdraw",
                    "editQueued",
                    "withdrawQueued",
                    "inject" -> {
                String action =
                        switch (op) {
                            case "editQueued" -> "edit";
                            case "withdrawQueued" -> "withdraw";
                            case "withdraw" -> "withdrawSignal";
                            default -> op;
                        };
                data.put("turnId", payload.required("runId").asText()).put("action", action);
                if (payload.hasNonNull("expectedRevision"))
                    data.set("expectedRevision", payload.get("expectedRevision"));
                if (op.endsWith("Queued"))
                    data.set("expectedInputRevision", payload.required("expectedInputRevision"));
                if ("signal".equals(op)) {
                    data.set("key", payload.required("key"));
                    data.set("value", payload.required("value"));
                }
                if ("withdraw".equals(op)) data.set("signalId", payload.required("signalId"));
                if (List.of("steer", "inject", "editQueued").contains(op))
                    data.set("input", textInput(payload.required("input")));
                if ("respond".equals(op)) {
                    if (!payload.path("response").isBoolean())
                        throw new IllegalArgumentException("Approval must be boolean");
                    data.put("action", "approve")
                            .put("interactionId", payload.required("interactionId").asText())
                            .put("approved", payload.required("response").asBoolean());
                }
            }
            default ->
                    throw new IllegalArgumentException(
                            "Operation unavailable for this Runtime binding");
        }
        if (payload.hasNonNull("threadId")) data.set("threadId", payload.get("threadId"));
        var receipt = client.call(p, "control", data.put("requestId", requestId));
        return object().put("requestId", requestId)
                .put("runId", receipt.required("turnId").asText())
                .put("status", receipt.required("status").asText());
    }

    private static TurnView project(SessionKey key, JsonNode run) {
        return new TurnView(
                ManagedProfileStore.primaryThread(key),
                run.required("runId").asText(),
                TurnStatus.valueOf(run.required("status").asText()),
                run.path("revision").asLong(),
                run.path("inputRevision").asInt(1),
                run.path("inputMessageId").asText(),
                run.path("cancellationRequested").asBoolean(),
                run.get("output"),
                run.path("error").asText(null),
                null,
                null,
                null);
    }

    @Override
    public List<TurnView> turns(SessionKey key) {
        var turns = new ArrayList<TurnView>();
        var query = object().put("limit", 500);
        var profile = profiles.get(key);
        while (true) {
            var page = client.call(profile, "runs", query);
            for (var row : page.required("items"))
                turns.add(project(key, RuntimeProjection.run(row)));
            if (!page.hasNonNull("cursor")) break;
            query.set("cursor", page.required("cursor"));
        }
        return turns;
    }

    @Override
    public TurnView turn(SessionKey key, String id) {
        return project(key, request(key, "run", object().put("runId", id), "read"));
    }

    @Override
    public List<Interaction> interactions(SessionKey key, String run) {
        var items = new ArrayList<Interaction>();
        for (var item : snapshot(profiles.get(key)).at("/projection/interactions"))
            if (run.equals(item.path("runId").asText()))
                items.add(
                        new Interaction(
                                "main",
                                run,
                                null,
                                item.required("id").asText(),
                                item.required("requestId").asText(),
                                run,
                                null,
                                "confirmation",
                                "pending",
                                false,
                                item.required("call")));
        return items;
    }

    @Override
    public Optional<TurnReceipt> admission(ThreadKey thread, String requestId) {
        var receipt =
                client.call(
                        profiles.get(thread.session()), "receipt", Map.of("requestId", requestId));
        if (!receipt.path("found").asBoolean()) return Optional.empty();
        return Optional.of(
                new TurnReceipt(thread, requestId, receipt.at("/result/turnId").asText()));
    }

    @Override
    public void cancelActive(SessionKey key, String requestId) {
        sync(profiles.get(key));
        for (var turn : turns(key))
            if (!turn.status().terminal())
                command(
                        key,
                        turn.turnId(),
                        "cancel",
                        "stop-" + DurableJson.hash(List.of(requestId, turn.turnId())));
    }

    @Override
    public void fork(
            SessionKey source, SessionKey target, long position, String id, boolean create) {
        if (!create) throw new IllegalArgumentException("Fork requires a new session");
        var original = profiles.get(source);
        requireAdmissionOpen();
        var copy =
                new ManagedProfile(
                        ManagedProfile.specification(
                                target,
                                original.binding().definitionVersion(),
                                original.binding().stateVersion()),
                        original.tenant(),
                        original.namespace(),
                        original.owner(),
                        original.resolved(),
                        original.model(),
                        original.tools());
        var spec = binding(original);
        requireCurrentEngine(spec);
        client.call(
                copy,
                "create",
                Map.of(
                        "definition",
                        RuntimeDefinition.freeze(original, spec),
                        "fork",
                        Map.of("source", source.sessionId(), "position", position)));
        records.transaction(
                target.storageKey(),
                tx -> {
                    tx.put(BINDING, spec);
                    return null;
                });
    }

    @Override
    public boolean settled(SessionKey key) {
        return !client.call(profiles.get(key), "pending", Map.of()).path("active").asBoolean();
    }

    @Override
    public SubmitReceipt submit(
            SessionKey key, String requestId, JsonNode input, JsonNode actor, long maxModelCalls) {
        var p = profiles.get(key);
        bind(p);
        return submitCommand(
                p,
                requestId,
                DurableJson.value(Map.of("input", input, "maxModelCalls", maxModelCalls)),
                actor,
                k -> {});
    }

    static JsonNode textInput(JsonNode value) {
        if (value.isTextual() && !value.asText().isBlank()) return value;
        var blocks = value.path("content");
        if (!blocks.isArray()) throw new IllegalArgumentException("Text input required");
        var text = new StringBuilder();
        for (var part : blocks) {
            if (!"text".equals(part.path("type").asText()) || !part.path("text").isTextual())
                throw new IllegalArgumentException("Only text blocks supported");
            text.append(part.path("text").asText());
        }
        if (text.toString().isBlank()) throw new IllegalArgumentException("Text input required");
        return DurableJson.value(text.toString());
    }

    @Override
    public SubmitReceipt submitCommand(
            ManagedProfile profile,
            String requestId,
            JsonNode payload,
            JsonNode actor,
            Consumer<SessionKey> refresh) {
        var input = textInput(payload.required("input"));
        var limit = payload.path("maxModelCalls");
        if (!limit.isMissingNode()
                && !limit.isNull()
                && (!limit.isIntegralNumber()
                        || !limit.canConvertToInt()
                        || limit.intValue() < 1
                        || limit.intValue() > 1000))
            throw new IllegalArgumentException("Model calls must be 1..1000");
        var tokens = payload.path("maxTokensPerTurn");
        if (!tokens.isMissingNode()
                && !tokens.isNull()
                && (!tokens.isIntegralNumber()
                        || !tokens.canConvertToInt()
                        || tokens.intValue() < 1
                        || tokens.intValue() > 1_000_000_000))
            throw new IllegalArgumentException("Token limit must be 1..1000000000");
        var key = profile.session().key();
        var run = DurableJson.hash(List.of(key, requestId));
        var digest = DurableJson.hash(List.of("submit", payload, actor));
        var command = TurnAdmissions.commandPart(requestId);
        var engine = binding(profile);
        // A delegated child can start while its already accepted parent is draining.
        // Only the platform can attach this record. Public requests cannot set it.
        var parent = records.snapshot(key.storageKey(), tx -> tx.get("platform:parent"));
        boolean child = parent != null;
        boolean teamRoot = !child && profile.resolved().path("teamwork").asBoolean();
        var entry =
                DurableJson.value(
                        new Admission(requestId, input, actor, profile.owner(), limit.asLong(100)));
        // Reserve the actor, budget and idempotency key before any Worker can see this Turn.
        var admitted =
                records.transaction(
                        ManagedTasks.scope(key),
                        tx -> {
                            var policy = ManagedProfileStore.currentPolicy(tx);
                            ManagedAccess.authorize(tx, profile.owner(), actor, policy, "invoke");
                            var lifecycle = tx.get("platform:lifecycle");
                            if (lifecycle != null && !"active".equals(lifecycle.asText()))
                                throw new SecurityException("Session not active");
                            var prior = tx.get(command);
                            if (prior != null) {
                                if (!digest.equals(prior.path("digest").asText()))
                                    throw new DurableException(
                                            DurableException.Code.CONFLICT,
                                            "Command identity reused");
                                return prior.has("result");
                            }
                            // Old admissions may replay their receipt or resume after a crash.
                            // Only fresh submissions require the current engine.
                            requireCurrentEngine(engine);
                            if (!child) requireAdmissionOpen();
                            tx.put(
                                    command,
                                    object().put("digest", digest).put("operation", "submit"));
                            tx.put(RUN + run, entry);
                            if (teamRoot) {
                                var limits = profile.resolved().required("teamLimits");
                                long deadline =
                                        tx.now()
                                                + limits.required("timeoutSeconds").asLong() * 1000;
                                tx.put(
                                        LIMIT + run,
                                        object().put("rootSessionId", key.sessionId())
                                                .put("rootTurnId", run)
                                                .put(
                                                        "maxModelCalls",
                                                        Math.min(
                                                                limit.asLong(1000),
                                                                limits.required("maxModelCalls")
                                                                        .asLong()))
                                                .put(
                                                        "maxParallel",
                                                        limits.required("maxParallel").asInt())
                                                .put("deadline", deadline));
                                tx.schedule(DEADLINES, run, deadline, DurableJson.value(key));
                            }
                            ManagedAccess.grant(tx, run, policy, entry);
                            return false;
                        });
        var result = new SubmitReceipt(requestId, run);
        if (admitted) return result;
        sync(profile);
        records.transaction(
                ManagedTasks.scope(key),
                tx -> {
                    if (!tx.get(command).has("result"))
                        tx.schedule(
                                RECEIPTS,
                                run,
                                tx.now() + 1500,
                                DurableJson.value(
                                        Map.of(
                                                "session", key, "request", requestId, "at",
                                                tx.now())));
                    return null;
                });
        schedule(key);
        var submission =
                object().put("requestId", requestId)
                        .put("turnId", run)
                        .put("input", input.asText())
                        .put("maxModelCalls", limit.asLong(100));
        if (teamRoot) {
            var budget = records.snapshot(ManagedTasks.scope(key), tx -> tx.get(LIMIT + run));
            if (budget != null) submission.set("taskBudget", budget);
        } else if (child) {
            var rootRun =
                    records.snapshot(ManagedTasks.scope(key), tx -> tx.get("platform:rootRunId"));
            if (rootRun != null) {
                var root = DurableJson.convert(parent, SessionKey.class);
                if (records.snapshot(
                        ManagedTasks.scope(root), tx -> tx.get(LIMIT + rootRun.asText()) != null)) {
                    submission
                            .putObject("taskBudget")
                            .put("rootSessionId", root.sessionId())
                            .set("rootTurnId", rootRun);
                }
            }
        }
        if (tokens.isIntegralNumber()) submission.put("maxTokensPerTurn", tokens.intValue());
        if (payload.has("expectedPlacementRevision"))
            submission.set("expectedPlacementRevision", payload.get("expectedPlacementRevision"));
        var receipt = client.call(profile, "submit", submission);
        if (!run.equals(receipt.required("turnId").asText()))
            throw new DurableException(
                    DurableException.Code.CONFLICT, "Mismatched Runtime receipt");
        confirm(key, run);
        return result;
    }

    private void confirm(SessionKey key, String run) {
        records.transaction(
                ManagedTasks.scope(key),
                tx -> {
                    var entry = tx.get(RUN + run);
                    if (entry == null) throw new SecurityException("Unknown admission");
                    tx.schedule(RECEIPTS, run, -1, null);
                    String rid = entry.required("requestId").asText();
                    String part = TurnAdmissions.commandPart(rid);
                    var prior = (ObjectNode) tx.get(part);
                    if (!prior.has("result")) {
                        prior.set("result", DurableJson.value(new SubmitReceipt(rid, run)));
                        tx.put(part, prior);
                        ManagedActivity.track(tx, key, run, entry.required("actor"));
                    }
                    return null;
                });
    }

    private void authorizeRun(ManagedProfile p, String run) {
        records.snapshot(
                ManagedTasks.scope(p.session().key()),
                tx -> {
                    var entry = tx.get(RUN + run);
                    if (entry == null) throw new SecurityException("Unknown admission");
                    var policy = ManagedAccess.executionPolicy(tx, run, entry);
                    ManagedAccess.authorize(
                            tx, p.owner(), entry.required("actor"), policy, "invoke");
                    return null;
                });
    }

    @Override
    public void authorizeStart(ExecutionRequest req, Consumer<SessionKey> refresh) {
        authorizeTool(req);
    }

    @Override
    public void authorizeExecution(ExecutionRequest req) {
        var p = profiles.get(req.session());
        p.binding(req.call().name(), "hands").verify(req);
        var fact = client.call(p, "turn", Map.of("turnId", req.turnId()));
        for (var tool : fact.path("tools"))
            if (req.executionId().equals(tool.path("executionId").asText())
                    && req.call().name().equals(tool.path("name").asText())
                    && req.call().callId().equals(tool.path("callId").asText())) return;
        throw new SecurityException("Unknown execution");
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
}
