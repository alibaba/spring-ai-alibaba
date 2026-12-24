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
package io.ma.managed.server.agentservice.execution;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.Interaction;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnReceipt;
import io.agentscope.durable.DurableTypes.TurnView;
import io.ma.managed.server.durable.ManagedProfile;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

/** Execution boundary. Platform code never holds an in-process session or inference engine. */
public interface AgentExecution {
    /** Check admission before allocating a new session identity. Existing receipts bypass this gate. */
    default void checkNewSession(ManagedProfile profile) {}

    void bind(ManagedProfile profile);

    JsonNode resources(ManagedProfile profile);

    JsonNode request(SessionKey key, String operation, JsonNode payload, String requestId);

    List<TurnView> turns(SessionKey key);

    TurnView turn(SessionKey key, String id);

    List<Interaction> interactions(SessionKey key, String run);

    Optional<TurnReceipt> admission(ThreadKey thread, String requestId);

    void cancelActive(SessionKey key, String requestId);

    void fork(
            SessionKey source, SessionKey target, long position, String requestId, boolean create);

    default JsonNode command(
            SessionKey key, String run, String operation, String requestId, Object... fields) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("runId", run);
        for (int i = 0; i < fields.length; i += 2) payload.put((String) fields[i], fields[i + 1]);
        return request(key, operation, DurableJson.value(payload), requestId);
    }
}
