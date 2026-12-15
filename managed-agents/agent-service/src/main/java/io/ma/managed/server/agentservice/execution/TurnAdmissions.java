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
import io.agentscope.durable.DurableMessages.Input;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.ma.managed.server.durable.ManagedProfile;
import java.util.function.Consumer;

/** Admits a Turn with its platform authorization, command receipt and budget. */
public interface TurnAdmissions {
    String RUN = "platform:run:";
    String DEADLINES = "platform-team-deadlines";
    String LIMIT = "platform:team-limit:";
    String GRANT = "platform:grant:";

    static String commandPart(String requestId) {
        return "platform:command:" + DurableJson.hash(requestId);
    }

    record Admission(
            String requestId, JsonNode input, JsonNode actor, String owner, long maxModelCalls) {}

    record SubmitReceipt(String requestId, String runId) {}

    static Input input(JsonNode value) {
        return value.isTextual()
                ? Input.text(value.asText())
                : DurableJson.convert(value, Input.class);
    }

    SubmitReceipt submit(
            SessionKey session,
            String requestId,
            JsonNode input,
            JsonNode actor,
            long maxModelCalls);

    SubmitReceipt submitCommand(
            ManagedProfile profile,
            String requestId,
            JsonNode payload,
            JsonNode actor,
            Consumer<SessionKey> refreshPolicy);

    boolean settled(SessionKey session);

    boolean sandboxSettled(SessionKey root);

    void authorizeStart(ExecutionRequest request, Consumer<SessionKey> refreshPolicy);

    void authorizeExecution(ExecutionRequest request);
}
