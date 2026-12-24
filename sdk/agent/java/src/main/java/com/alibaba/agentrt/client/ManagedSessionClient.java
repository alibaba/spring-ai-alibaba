/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.agentrt.client;

import static com.alibaba.agentrt.client.ServiceClient.key;
import static com.alibaba.agentrt.client.ServiceClient.query;
import static com.alibaba.agentrt.client.ServiceClient.segment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Managed resource admission and the canonical Durable Run, signal, event and checkpoint APIs. */
public final class ManagedSessionClient {
    private static final String ROOT = "/v1/sessions";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> TERMINAL = Set.of("SUCCEEDED", "FAILED", "CANCELLED");
    private final ServiceClient transport;

    ManagedSessionClient(ServiceClient transport) {
        this.transport = transport;
    }

    public JsonNode create(JsonNode resources, String requestId)
            throws IOException, InterruptedException {
        return transport.request(ROOT, "POST", resources, key(requestId));
    }

    public JsonNode inbox(JsonNode options) throws IOException, InterruptedException {
        return transport.request(ROOT + "/inbox", "POST", options, UUID.randomUUID().toString());
    }

    public JsonNode recent(ObjectNode options) throws IOException, InterruptedException {
        return inbox(options.deepCopy().put("view", "recent"));
    }

    public JsonNode inboxPage(ObjectNode options) throws IOException, InterruptedException {
        return inbox(options.deepCopy().put("view", "tasks"));
    }

    public JsonNode businessInbox(String cursor, String view, int limit)
            throws IOException, InterruptedException {
        String path =
                "/api/v1/inbox"
                        + ServiceClient.query(
                                "tenant",
                                transport.tenant(),
                                "namespace",
                                transport.namespace(),
                                "view",
                                view,
                                "cursor",
                                cursor,
                                "limit",
                                limit);
        return transport.request(path, "GET", null, null);
    }

    public JsonNode unifiedInbox(ObjectNode options, String businessCursor)
            throws IOException, InterruptedException {
        ObjectNode page = (ObjectNode) inboxPage(options);
        page.set(
                "business",
                businessInbox(
                        businessCursor,
                        "unread".equals(options.path("filter").asText()) ? "unread" : "action",
                        options.path("limit").asInt(40)));
        return page;
    }

    public JsonNode deliveries(String session, String after)
            throws IOException, InterruptedException {
        var body = JSON.createObjectNode();
        if (after != null) body.put("after", after);
        return request(session, "deliveries", body, UUID.randomUUID().toString());
    }

    public JsonNode retryDelivery(String session, JsonNode delivery, String requestId)
            throws IOException, InterruptedException {
        var body = JSON.createObjectNode();
        for (String field : List.of("id", "runId", "attempts"))
            body.set(field, delivery.required(field));
        return request(session, "retryDelivery", body, key(requestId));
    }

    public JsonNode claimDelivery(String session, String runId)
            throws IOException, InterruptedException {
        return request(
                session,
                "claimDelivery",
                JSON.createObjectNode().put("runId", runId),
                UUID.randomUUID().toString());
    }

    public JsonNode ackDelivery(String session, JsonNode grant, ObjectNode result)
            throws IOException, InterruptedException {
        var body = result.deepCopy();
        body.set("lease", grant.required("lease"));
        body.set("runId", grant.required("runId"));
        return request(session, "ackDelivery", body, UUID.randomUUID().toString());
    }

    public JsonNode teamAudit(String session) throws IOException, InterruptedException {
        return request(session, "teamAudit", JSON.createObjectNode(), UUID.randomUUID().toString());
    }

    public JsonNode taskTree(String session, String rootRunId)
            throws IOException, InterruptedException {
        var body = JSON.createObjectNode();
        if (rootRunId != null) body.put("runId", rootRunId);
        return request(session, "taskTree", body, UUID.randomUUID().toString());
    }

    private ObjectNode taskRef(JsonNode task) {
        var ref = JSON.createObjectNode();
        for (String field : List.of("sessionId", "rootRunId", "runId"))
            ref.set(field, task.required(field));
        return ref;
    }

    public JsonNode retryTask(String session, JsonNode task, String requestId)
            throws IOException, InterruptedException {
        return request(session, "retryTask", taskRef(task), requestId);
    }

    private ObjectNode decisionRef(JsonNode decision) {
        var ref = taskRef(decision);
        ref.set("executionId", decision.required("executionId"));
        ref.set("revision", decision.required("revision"));
        return ref;
    }

    public JsonNode reconcileTask(String session, JsonNode decision, String requestId)
            throws IOException, InterruptedException {
        return request(session, "reconcileTask", decisionRef(decision), requestId);
    }

    public JsonNode reauthorizeTask(String session, JsonNode decision, String requestId)
            throws IOException, InterruptedException {
        return request(session, "reauthorizeTask", decisionRef(decision), requestId);
    }

    public JsonNode respondTask(
            String session, JsonNode task, String interactionId, boolean approved, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "respondTask",
                taskRef(task).put("interactionId", interactionId).put("response", approved),
                requestId);
    }

    public JsonNode steerTask(String session, JsonNode task, String input, String requestId)
            throws IOException, InterruptedException {
        return request(session, "steerTask", taskRef(task).put("input", input), requestId);
    }

    public JsonNode cancelTask(String session, JsonNode task, String requestId)
            throws IOException, InterruptedException {
        return request(session, "cancelTask", taskRef(task), requestId);
    }

    public JsonNode triggers(String session) throws IOException, InterruptedException {
        return request(session, "triggers", JSON.createObjectNode(), UUID.randomUUID().toString());
    }

    public JsonNode createTrigger(String session, JsonNode spec, String requestId)
            throws IOException, InterruptedException {
        return request(session, "createTrigger", spec, requestId);
    }

    public JsonNode fireTrigger(
            String session, String trigger, String event, String text, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "fireTrigger",
                JSON.createObjectNode().put("id", trigger).put("eventId", event).put("text", text),
                requestId);
    }

    public JsonNode disableTrigger(String session, String trigger, String requestId)
            throws IOException, InterruptedException {
        return request(
                session, "disableTrigger", JSON.createObjectNode().put("id", trigger), requestId);
    }

    public JsonNode members(String session) throws IOException, InterruptedException {
        return request(session, "members", JSON.createObjectNode(), UUID.randomUUID().toString());
    }

    public JsonNode invite(
            String session, String username, String role, long expiresAt, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "invite",
                JSON.createObjectNode()
                        .put("username", username)
                        .put("role", role)
                        .put("expiresAt", expiresAt),
                requestId);
    }

    public JsonNode revoke(String session, String userId, String requestId)
            throws IOException, InterruptedException {
        return request(session, "revoke", JSON.createObjectNode().put("user", userId), requestId);
    }

    public JsonNode connectChannel(
            String session, String channel, String subject, long expiresAt, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "connectChannel",
                JSON.createObjectNode()
                        .put("channel", channel)
                        .put("subject", subject)
                        .put("expiresAt", expiresAt),
                requestId);
    }

    public JsonNode disconnectChannel(String session, String id, String requestId)
            throws IOException, InterruptedException {
        return request(
                session, "disconnectChannel", JSON.createObjectNode().put("id", id), requestId);
    }

    public JsonNode sessions(String after, int limit) throws IOException, InterruptedException {
        pageSize(limit, 100);
        return transport.request(ROOT + query("after", after, "limit", limit), "GET", null, null);
    }

    public JsonNode session(String session) throws IOException, InterruptedException {
        return transport.request(path(session), "GET", null, null);
    }

    /** The request identity is retained by Durable across response loss and retries. */
    public JsonNode request(String session, String operation, JsonNode payload, String requestId)
            throws IOException, InterruptedException {
        var body = JSON.createObjectNode().put("operation", operation);
        body.set("payload", payload);
        return transport.request(path(session) + "/requests", "POST", body, key(requestId));
    }

    public JsonNode placement(String session) throws IOException, InterruptedException {
        return request(session, "placement", JSON.createObjectNode(), UUID.randomUUID().toString());
    }

    /** Preserve existing routes, submit the user's reviewed revision and confirm device identities. */
    public JsonNode configurePlacement(
            String session, JsonNode view, ObjectNode changes, String requestId)
            throws IOException, InterruptedException {
        changes.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!Set.of("tools", "harnessDevice").contains(name))
                                throw new IllegalArgumentException(
                                        "Unsupported placement field " + name);
                        });
        if (changes.has("tools") && !changes.get("tools").isObject())
            throw new IllegalArgumentException("tools must be an object");
        var tools = (ObjectNode) view.required("tools").deepCopy();
        changes.path("tools")
                .fields()
                .forEachRemaining(
                        item -> {
                            var name = item.getKey();
                            boolean supported = false;
                            for (var value : view.required("availableTools"))
                                if (name.equals(value.asText())) supported = true;
                            if (!supported)
                                throw new IllegalArgumentException(
                                        "Tool cannot be assigned to a device");
                            if (item.getValue().isNull()) tools.remove(name);
                            else tools.set(name, item.getValue());
                        });
        var payload = JSON.createObjectNode();
        payload.set("expectedPlacementRevision", view.required("revision"));
        payload.set(
                "harnessDevice",
                changes.has("harnessDevice")
                        ? changes.get("harnessDevice")
                        : view.get("harnessDevice"));
        payload.set("tools", tools);
        var devices = payload.putObject("confirmDevices");
        for (var peer : view.required("devices"))
            devices.set(peer.required("deviceId").asText(), peer.required("confirmation"));
        return request(session, "configurePlacement", payload, key(requestId));
    }

    public JsonNode exportContext(String session, ObjectNode selection)
            throws IOException, InterruptedException {
        return request(session, "exportContext", selection, UUID.randomUUID().toString());
    }

    public JsonNode importContext(
            String session, JsonNode preview, String confirmedDigest, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "importContext",
                SessionTransfer.confirmed(preview, confirmedDigest),
                key(requestId));
    }

    public JsonNode submit(String session, JsonNode input, long maxModelCalls, String requestId)
            throws IOException, InterruptedException {
        return submit(session, input, maxModelCalls, requestId, null);
    }

    public JsonNode submit(
            String session,
            JsonNode input,
            long maxModelCalls,
            String requestId,
            Long expectedPlacementRevision)
            throws IOException, InterruptedException {
        if (maxModelCalls < 1 || maxModelCalls > 1000)
            throw new IllegalArgumentException("Model budget must be 1..1000");
        try {
            var data = JSON.createObjectNode().put("maxModelCalls", maxModelCalls);
            data.set("input", input);
            if (expectedPlacementRevision != null)
                data.put("expectedPlacementRevision", expectedPlacementRevision);
            return request(session, "submit", data, requestId);
        } catch (IOException failure) {
            if (failure instanceof ServiceAPIException api && api.status() < 500) throw failure;
            // A connection can close after acceptance. Never replay a submission to discover its
            // result.
            try {
                var result = receipt(session, requestId).path("result");
                if (requestId.equals(result.path("requestId").asText())
                        && !result.path("runId").asText("").isBlank()) return result;
            } catch (IOException lookupFailure) {
                failure.addSuppressed(lookupFailure);
            }
            throw failure;
        }
    }

    public JsonNode run(String session, String runId) throws IOException, InterruptedException {
        return request(
                session, "run", JSON.createObjectNode().put("runId", runId), "read:" + runId);
    }

    public JsonNode signal(
            String session, String runId, String signalKey, JsonNode value, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "signal",
                JSON.createObjectNode()
                        .put("runId", runId)
                        .put("key", signalKey)
                        .set("value", value),
                requestId);
    }

    public JsonNode respond(
            String session, String runId, String interactionId, JsonNode response, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "respond",
                JSON.createObjectNode()
                        .put("runId", runId)
                        .put("interactionId", interactionId)
                        .set("response", response),
                requestId);
    }

    public JsonNode respond(
            String session, String runId, String interactionId, boolean approved, String requestId)
            throws IOException, InterruptedException {
        return respond(session, runId, interactionId, JSON.valueToTree(approved), requestId);
    }

    public JsonNode steer(String session, String runId, JsonNode input, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "steer",
                JSON.createObjectNode().put("runId", runId).set("input", input),
                requestId);
    }

    public JsonNode inject(String session, String runId, JsonNode input, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "inject",
                JSON.createObjectNode().put("runId", runId).set("input", input),
                requestId);
    }

    public JsonNode resume(
            String session,
            String runId,
            String waitingKey,
            long expectedRevision,
            String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "resume",
                JSON.createObjectNode()
                        .put("runId", runId)
                        .put("waitingKey", waitingKey)
                        .put("expectedRevision", expectedRevision),
                requestId);
    }

    public JsonNode cancel(String session, String runId, String requestId)
            throws IOException, InterruptedException {
        return request(session, "cancel", JSON.createObjectNode().put("runId", runId), requestId);
    }

    public JsonNode withdraw(String session, String runId, String signalId, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "withdraw",
                JSON.createObjectNode().put("runId", runId).put("signalId", signalId),
                requestId);
    }

    public JsonNode events(String session, String cursor, int limit)
            throws IOException, InterruptedException {
        pageSize(limit, 1000);
        return transport.request(
                path(session) + "/events" + query("cursor", cursor, "limit", limit),
                "GET",
                null,
                null);
    }

    /** Closing this stream only detaches observation. Last-Event-ID resumes committed events. */
    public ServiceClient.EventStream stream(String session, String cursor)
            throws IOException, InterruptedException {
        return transport.eventStream(path(session) + "/events/stream", cursor);
    }

    public JsonNode checkpoints(String session, long after, int limit)
            throws IOException, InterruptedException {
        pageSize(limit, 1000);
        return request(
                session,
                "checkpoints",
                JSON.createObjectNode().put("after", after).put("limit", limit),
                "checkpoints");
    }

    public JsonNode restore(String session, long position, long expectedPosition, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "restore",
                JSON.createObjectNode()
                        .put("position", position)
                        .put("expectedPosition", expectedPosition),
                requestId);
    }

    public JsonNode fork(String session, long position, String requestId)
            throws IOException, InterruptedException {
        return request(
                session, "fork", JSON.createObjectNode().put("position", position), requestId);
    }

    public JsonNode lifecycle(String session, String state, String requestId)
            throws IOException, InterruptedException {
        return request(
                session, "lifecycle", JSON.createObjectNode().put("state", state), requestId);
    }

    public record Bootstrap(JsonNode view, JsonNode capabilities) {}

    public Bootstrap bootstrap(String session) throws IOException, InterruptedException {
        var view = session(session);
        if (!session.equals(view.path("id").asText())
                || !session.equals(
                        view.path("snapshot").path("session").path("sessionId").asText()))
            throw new IOException("Snapshot belongs to another session");
        return new Bootstrap(view, capabilities(session));
    }

    public JsonNode rename(String session, String title, String requestId)
            throws IOException, InterruptedException {
        if (title == null || title.isBlank()) throw new IllegalArgumentException("Title required");
        var metadata = JSON.createObjectNode();
        var current = session(session).path("metadata").path("metadata");
        if (current.isObject()) metadata.set("metadata", current);
        return metadata(session, metadata.put("title", title.trim()), requestId);
    }

    public JsonNode capabilities(String session) throws IOException, InterruptedException {
        return request(session, "capabilities", JSON.createObjectNode(), "read:capabilities");
    }

    public JsonNode receipt(String session, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "receipt",
                JSON.createObjectNode().put("requestId", requestId),
                "read:receipt");
    }

    public JsonNode snapshot(String session) throws IOException, InterruptedException {
        return request(session, "snapshot", JSON.createObjectNode(), "read:snapshot");
    }

    public JsonNode runs(String session, String cursor, int limit)
            throws IOException, InterruptedException {
        return request(
                session,
                "runs",
                JSON.createObjectNode().put("cursor", cursor).put("limit", limit),
                "read:runs");
    }

    public JsonNode history(String session, String cursor, int limit)
            throws IOException, InterruptedException {
        return request(
                session,
                "history",
                JSON.createObjectNode().put("cursor", cursor).put("limit", limit),
                "read:history");
    }

    public JsonNode interactions(String session, String runId)
            throws IOException, InterruptedException {
        return request(
                session,
                "interactions",
                JSON.createObjectNode().put("runId", runId),
                "read:interactions");
    }

    public JsonNode jobs(String session, String parentId, String cursor, int limit)
            throws IOException, InterruptedException {
        var query = JSON.createObjectNode().put("limit", limit);
        if (parentId != null) query.put("parentId", parentId);
        if (cursor != null) query.put("cursor", cursor);
        return request(session, "jobs", query, "read:jobs");
    }

    public JsonNode evaluation(String session, String runId)
            throws IOException, InterruptedException {
        return request(
                session,
                "evaluation",
                JSON.createObjectNode().put("runId", runId),
                "read:evaluation");
    }

    public JsonNode editQueued(
            String session, String runId, long revision, String input, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "editQueued",
                JSON.createObjectNode()
                        .put("runId", runId)
                        .put("expectedInputRevision", revision)
                        .put("input", input),
                requestId);
    }

    public JsonNode withdrawQueued(String session, String runId, long revision, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "withdrawQueued",
                JSON.createObjectNode().put("runId", runId).put("expectedInputRevision", revision),
                requestId);
    }

    public JsonNode cancelBatch(String session, List<String> runIds, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "cancelBatch",
                JSON.createObjectNode().set("runIds", JSON.valueToTree(runIds)),
                requestId);
    }

    public JsonNode controlJob(
            String session,
            String jobId,
            String threadId,
            String action,
            ObjectNode arguments,
            String requestId)
            throws IOException, InterruptedException {
        if (!Set.of("steer", "pause", "cancel", "resume").contains(action))
            throw new IllegalArgumentException("Unknown job control");
        return request(
                session,
                action,
                arguments.deepCopy().put("runId", jobId).put("threadId", threadId),
                requestId);
    }

    public JsonNode usage(String session, String runId) throws IOException, InterruptedException {
        return request(
                session,
                "usage",
                runId == null
                        ? JSON.createObjectNode()
                        : JSON.createObjectNode().put("runId", runId),
                "read:usage");
    }

    public JsonNode budget(String session) throws IOException, InterruptedException {
        return request(session, "budget", JSON.createObjectNode(), "read:budget");
    }

    public JsonNode setBudget(
            String session, long maxModelCalls, long expectedRevision, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "budget.set",
                JSON.createObjectNode()
                        .put("maxModelCalls", maxModelCalls)
                        .put("expectedRevision", expectedRevision),
                requestId);
    }

    public JsonNode convertQueuedToSteer(
            String session,
            String sourceRunId,
            String targetRunId,
            long expectedInputRevision,
            String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "convertQueuedToSteer",
                JSON.createObjectNode()
                        .put("sourceRunId", sourceRunId)
                        .put("targetRunId", targetRunId)
                        .put("expectedInputRevision", expectedInputRevision),
                requestId);
    }

    public JsonNode files(String session, String after, int limit)
            throws IOException, InterruptedException {
        return request(
                session,
                "files",
                JSON.createObjectNode()
                        .put("after", after == null ? "" : after)
                        .put("limit", limit),
                "read:files");
    }

    public JsonNode artifacts(String session, String after, int limit)
            throws IOException, InterruptedException {
        return request(
                session,
                "artifacts",
                JSON.createObjectNode()
                        .put("after", after == null ? "" : after)
                        .put("limit", limit),
                "read:artifacts");
    }

    public JsonNode file(String session, String id) throws IOException, InterruptedException {
        return request(session, "file.get", JSON.createObjectNode().put("id", id), "read:file.get");
    }

    public JsonNode fileContent(String session, String id)
            throws IOException, InterruptedException {
        return request(
                session,
                "file.content",
                JSON.createObjectNode().put("id", id),
                "read:file.content");
    }

    public JsonNode upload(
            String session, String name, String mediaType, String base64, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "file.put",
                JSON.createObjectNode()
                        .put("name", name)
                        .put("mediaType", mediaType)
                        .put("base64", base64),
                requestId);
    }

    public JsonNode artifact(String session, String id) throws IOException, InterruptedException {
        return request(
                session,
                "artifact.get",
                JSON.createObjectNode().put("id", id),
                "read:artifact.get");
    }

    public JsonNode publish(String session, String fileId, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "artifact.publish",
                JSON.createObjectNode().put("fileId", fileId),
                requestId);
    }

    public JsonNode deleteArtifact(String session, String id, String requestId)
            throws IOException, InterruptedException {
        return request(
                session, "artifact.delete", JSON.createObjectNode().put("id", id), requestId);
    }

    public JsonNode metadata(String session, JsonNode metadata, String requestId)
            throws IOException, InterruptedException {
        return request(session, "metadata", metadata, requestId);
    }

    public JsonNode resume(String session, String runId, long expectedRevision, String requestId)
            throws IOException, InterruptedException {
        return request(
                session,
                "resume",
                JSON.createObjectNode()
                        .put("runId", runId)
                        .put("expectedRevision", expectedRevision),
                requestId);
    }

    /** Returns the terminal Run, including FAILED/CANCELLED. Timeout never cancels execution. */
    public JsonNode awaitRun(String session, String runId, Duration timeout)
            throws IOException, InterruptedException {
        if (timeout.isNegative() || timeout.isZero())
            throw new IllegalArgumentException("Positive timeout required");
        long end = System.nanoTime() + timeout.toNanos();
        var body = JSON.createObjectNode().put("operation", "run");
        body.set("payload", JSON.createObjectNode().put("runId", runId));
        while (true) {
            long left = end - System.nanoTime();
            if (left <= 0) throw new IOException("Run wait timed out; execution continues");
            var run =
                    transport.request(
                            path(session) + "/requests",
                            "POST",
                            body,
                            "read:" + runId,
                            Map.of(),
                            Duration.ofNanos(left));
            var scope =
                    run.has("session") ? run.path("session") : run.path("thread").path("session");
            if (!runId.equals(run.path("runId").asText())
                    || !session.equals(scope.path("sessionId").asText()))
                throw new IOException("Run belongs to another scope");
            if (TERMINAL.contains(run.path("status").asText())) return run;
            Thread.sleep(
                    Math.min(
                            250,
                            Math.max(
                                    1,
                                    Duration.ofNanos(Math.max(0, end - System.nanoTime()))
                                            .toMillis())));
        }
    }

    private static String path(String session) {
        return ROOT + "/" + segment(session);
    }

    private static void pageSize(int limit, int maximum) {
        if (limit < 1 || limit > maximum) throw new IllegalArgumentException("Invalid page size");
    }
}
