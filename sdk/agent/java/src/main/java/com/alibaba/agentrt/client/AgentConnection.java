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

import com.alibaba.agentrt.AgentClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.util.UUID;
import java.util.function.Supplier;

/** Session operations common to an App Server and a Cloud Agents workspace. */
public final class AgentConnection {
    private final AgentClient local;
    private final ManagedSessionClient cloud;

    private AgentConnection(AgentClient local, ManagedSessionClient cloud) {
        this.local = local;
        this.cloud = cloud;
    }

    public static AgentConnection local(String endpoint, Supplier<String> token) {
        return new AgentConnection(new AgentClient(endpoint, token), null);
    }

    public static AgentConnection cloud(ServiceClient client) {
        return new AgentConnection(null, client.managedSessions());
    }

    public Session createSession(String agentId, String title)
            throws IOException, InterruptedException {
        var id = UUID.randomUUID().toString();
        if (local != null) return open(local.create(id, agentId, title).sessionId);
        var spec = JsonNodeFactory.instance.objectNode().put("agent", agentId).put("title", title);
        return open(cloud.create(spec, id).required("id").asText());
    }

    /** Create an empty private session with reviewed reference material. No Turn is submitted. */
    public Session importSession(
            JsonNode preview, String confirmedDigest, String agentId, String requestId)
            throws IOException, InterruptedException {
        String key = SessionTransfer.importKey(agentId, requestId);
        var content = SessionTransfer.confirmed(preview, confirmedDigest);
        var spec = JsonNodeFactory.instance.objectNode().put("title", "Imported conversation");
        if (local != null) {
            local.invoke(
                    "session/create",
                    spec.put("sessionId", key).put("agentId", agentId).put("private", true));
            local.open(key).command("importContext", content.put("requestId", key));
            return open(key);
        }
        String sessionId = cloud.create(spec.put("agent", agentId), key).required("id").asText();
        cloud.request(sessionId, "importContext", content, key);
        return open(sessionId);
    }

    public Session open(String sessionId) {
        return new Session(sessionId);
    }

    public final class Session {
        private final String id;
        private final AgentClient.Session localSession;

        private Session(String sessionId) {
            id = sessionId;
            localSession = local == null ? null : local.open(id);
        }

        public String sessionId() {
            return id;
        }

        public JsonNode placement() throws IOException, InterruptedException {
            return localSession != null
                    ? localSession.command("placement", JsonNodeFactory.instance.objectNode())
                    : cloud.placement(id);
        }

        /** Apply a reviewed patch. A JSON null restores execution to the cloud. */
        public JsonNode configurePlacement(JsonNode view, ObjectNode changes, String requestId)
                throws IOException, InterruptedException {
            if (cloud == null)
                throw new UnsupportedOperationException("Cloud Agents connection required");
            return cloud.configurePlacement(id, view, changes, requestId);
        }

        public JsonNode exportContext(ObjectNode selection)
                throws IOException, InterruptedException {
            return localSession != null
                    ? localSession.command("exportContext", selection)
                    : cloud.exportContext(id, selection);
        }

        public JsonNode exportContext() throws IOException, InterruptedException {
            return exportContext(JsonNodeFactory.instance.objectNode());
        }

        /** Import only into a newly created empty session. */
        public JsonNode importContext(JsonNode preview, String confirmedDigest, String requestId)
                throws IOException, InterruptedException {
            if (cloud != null) return cloud.importContext(id, preview, confirmedDigest, requestId);
            return localSession.command(
                    "importContext",
                    SessionTransfer.confirmed(preview, confirmedDigest)
                            .put("requestId", ServiceClient.key(requestId)));
        }

        /** Reuse requestId after a lost acknowledgement. Returns the durable Turn ID. */
        public String submit(String requestId, String input)
                throws IOException, InterruptedException {
            return submit(requestId, input, null);
        }

        public String submit(String requestId, String input, Long expectedPlacementRevision)
                throws IOException, InterruptedException {
            if (localSession != null) {
                if (expectedPlacementRevision == null) return localSession.submit(requestId, input);
                return localSession
                        .command(
                                "submit",
                                JsonNodeFactory.instance
                                        .objectNode()
                                        .put("requestId", requestId)
                                        .put("input", input)
                                        .put(
                                                "expectedPlacementRevision",
                                                expectedPlacementRevision))
                        .required("turnId")
                        .asText();
            }
            return cloud.submit(
                            id, TextNode.valueOf(input), 10, requestId, expectedPlacementRevision)
                    .required("runId")
                    .asText();
        }

        /** Projection and event payloads retain the selected service's native fields. */
        public JsonNode snapshot() throws IOException, InterruptedException {
            return localSession != null
                    ? localSession.snapshot()
                    : cloud.session(id).required("snapshot");
        }

        /** Recent work and older unfinished turns. Use historyCursor for earlier messages. */
        public JsonNode snapshot(int windowSize) throws IOException, InterruptedException {
            if (windowSize < 1 || windowSize > 250)
                throw new IllegalArgumentException("windowSize must be 1..250");
            var options =
                    JsonNodeFactory.instance
                            .objectNode()
                            .put("windowSize", windowSize)
                            .put("includeMessages", true);
            return localSession != null
                    ? localSession.command("snapshot", options)
                    : cloud.request(id, "snapshot", options, "read:snapshot");
        }

        /** Newest first. Supply the history cursor, independent of the event cursor. */
        public JsonNode historyBefore(String cursor, int limit)
                throws IOException, InterruptedException {
            var options =
                    JsonNodeFactory.instance
                            .objectNode()
                            .put("direction", "backward")
                            .put("limit", limit);
            if (cursor != null) options.put("cursor", cursor);
            return localSession != null
                    ? localSession.command("history", options)
                    : cloud.request(id, "history", options, "read:history");
        }

        public JsonNode events(String cursor, int limit) throws IOException, InterruptedException {
            return localSession != null
                    ? localSession.events(null, cursor, limit)
                    : cloud.events(id, cursor, limit);
        }

        public String findTurn(String requestId) throws IOException, InterruptedException {
            var receipt =
                    localSession != null
                            ? localSession.receipt(requestId)
                            : cloud.receipt(id, requestId);
            return receipt.path("result")
                    .path(localSession != null ? "turnId" : "runId")
                    .asText(null);
        }

        public void approve(String requestId, String turnId, String interactionId, boolean approved)
                throws IOException, InterruptedException {
            if (localSession != null) {
                localSession.control(
                        turnId,
                        "approve",
                        JsonNodeFactory.instance
                                .objectNode()
                                .put("requestId", requestId)
                                .put("interactionId", interactionId)
                                .put("approved", approved));
            } else {
                cloud.respond(id, turnId, interactionId, approved, requestId);
            }
        }

        public void steer(String requestId, String turnId, String input)
                throws IOException, InterruptedException {
            if (localSession != null) {
                localSession.control(
                        turnId,
                        "steer",
                        JsonNodeFactory.instance
                                .objectNode()
                                .put("requestId", requestId)
                                .put("input", input));
            } else {
                cloud.steer(id, turnId, TextNode.valueOf(input), requestId);
            }
        }

        public void cancel(String requestId, String turnId)
                throws IOException, InterruptedException {
            if (localSession != null) {
                localSession.control(
                        turnId,
                        "cancel",
                        JsonNodeFactory.instance.objectNode().put("requestId", requestId));
            } else {
                cloud.cancel(id, turnId, requestId);
            }
        }
    }
}
