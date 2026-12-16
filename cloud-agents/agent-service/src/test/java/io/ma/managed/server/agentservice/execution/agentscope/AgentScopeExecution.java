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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.Interaction;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnView;
import io.ma.managed.server.agentservice.execution.AgentExecution;
import io.ma.managed.server.durable.ManagedProfile;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Test-only in-memory driver for exercising platform policy without a network service. */
public final class AgentScopeExecution implements AgentExecution {
    private final DurableRuntime runtime;

    public AgentScopeExecution(DurableRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public void bind(ManagedProfile p) {
        runtime.createSession(p.session().key(), p.binding().harness());
    }

    @Override
    public JsonNode resources(ManagedProfile p) {
        return DurableJson.value(Map.of());
    }

    @Override
    public List<TurnView> turns(SessionKey key) {
        return runtime.getSession(key).snapshot().turns();
    }

    @Override
    public TurnView turn(SessionKey key, String id) {
        return runtime.getSession(key).getTurn(id).status();
    }

    @Override
    public List<Interaction> interactions(SessionKey key, String id) {
        return runtime.getSession(key).getTurn(id).pendingInteractions();
    }

    @Override
    public void cancelActive(SessionKey key, String requestId) {
        runtime.getSession(key).cancelActiveTurns(requestId, null);
    }

    @Override
    public void fork(SessionKey key, SessionKey target, long position, String id, boolean create) {
        var thread = runtime.getSession(key).mainThread();
        if (create) thread.forkSession(position, target, id);
        else thread.fork(position, runtime.getSession(target).mainThread().key(), id);
    }

    @Override
    public Optional<TurnReceipt> admission(ThreadKey thread, String id) {
        return runtime.backend().admission(thread, id);
    }

    @Override
    public JsonNode request(SessionKey key, String op, JsonNode payload, String id) {
        var s = runtime.getSession(key);
        switch (op) {
            case "snapshot" -> {
                var snapshot = (ObjectNode) DurableJson.value(s.snapshot());
                snapshot.set("runs", snapshot.remove("turns"));
                return snapshot;
            }
            case "events" -> {
                var page =
                        s.listEvents(
                                payload.path("cursor").asText(null),
                                payload.path("limit").asInt(100));
                var data = (ObjectNode) DurableJson.value(page);
                for (var event : data.required("events")) {
                    var e = (ObjectNode) event;
                    e.put("type", e.path("type").asText().replace("turn.", "run."));
                }
                return data;
            }
            case "respond" -> {
                return DurableJson.value(
                        s.getTurn(payload.required("runId").asText())
                                .respond(
                                        id,
                                        payload.required("interactionId").asText(),
                                        payload.required("response")));
            }
            case "cancel" -> {
                return DurableJson.value(s.getTurn(payload.required("runId").asText()).cancel(id));
            }
            default -> throw new UnsupportedOperationException(op);
        }
    }
}
