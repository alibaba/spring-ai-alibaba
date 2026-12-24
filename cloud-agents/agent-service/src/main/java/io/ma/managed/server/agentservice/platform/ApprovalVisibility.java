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
import io.agentscope.durable.DurableJson;
import java.util.function.Predicate;

/** A read grant exposes pending work. Only an approver may inspect its arguments. */
final class ApprovalVisibility {
    private ApprovalVisibility() {}

    static Object project(String operation, Object result, Predicate<String> allowed) {
        switch (operation) {
            case "session",
                    "snapshot",
                    "interactions",
                    "taskTree",
                    "receipt",
                    "metadata",
                    "lifecycle",
                    "fork" -> {}
            default -> {
                return result;
            }
        }
        JsonNode value = result instanceof JsonNode node ? node : DurableJson.value(result);
        JsonNode body = "receipt".equals(operation) ? value.path("result") : value;
        if (body.has("snapshot")) body = body.get("snapshot");
        if (body.isArray() && "interactions".equals(operation)) {
            if (body.isEmpty() || allowed.test("approve")) return result;
            var copy = body.deepCopy();
            restrict(copy);
            return copy;
        }
        var pending = body.at("/projection/interactions");
        boolean hideApprovals =
                (!pending.isEmpty() || body.has("tasks")) && !allowed.test("approve");
        boolean hideInputs = false;
        for (var message : body.at("/projection/messages")) {
            if (message.path("messageId").asText().startsWith("pending:")) {
                hideInputs = !allowed.test("invoke");
                break;
            }
        }
        if (!hideApprovals && !hideInputs) return result;
        JsonNode copy = value.deepCopy();
        JsonNode target = "receipt".equals(operation) ? copy.path("result") : copy;
        if (target.has("snapshot")) target = target.get("snapshot");
        if (hideApprovals) {
            restrict(target.at("/projection/interactions"));
            for (var task : target.path("tasks")) restrict(task.path("pending"));
        }
        if (hideInputs) {
            var keys = target.at("/projection/messages").fieldNames();
            while (keys.hasNext()) {
                if (keys.next().startsWith("pending:")) keys.remove();
            }
        }
        return copy;
    }

    private static void restrict(JsonNode items) {
        for (var item : items) {
            if (!(item instanceof ObjectNode action)) continue;
            action.put("canRespond", false);
            if (action.get("call") instanceof ObjectNode call) call.retain("name");
        }
    }
}
