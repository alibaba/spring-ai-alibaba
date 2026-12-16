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
package io.ma.managed.client;

import com.alibaba.cloud.ai.durable.AgentClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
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

        /** Reuse requestId after a lost acknowledgement. Returns the durable Turn ID. */
        public String submit(String requestId, String input)
                throws IOException, InterruptedException {
            if (localSession != null) return localSession.submit(requestId, input);
            return cloud.submit(id, TextNode.valueOf(input), 10, requestId)
                    .required("runId")
                    .asText();
        }

        /** Projection and event payloads retain the selected service's native fields. */
        public JsonNode snapshot() throws IOException, InterruptedException {
            return localSession != null
                    ? localSession.snapshot()
                    : cloud.session(id).required("snapshot");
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
