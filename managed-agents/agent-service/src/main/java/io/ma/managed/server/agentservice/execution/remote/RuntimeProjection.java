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
package io.ma.managed.server.agentservice.execution.remote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Converts the Runtime read model to the existing /v1/sessions API. */
public final class RuntimeProjection {
    private RuntimeProjection() {}

    private static ObjectNode object() {
        return (ObjectNode) DurableJson.value(Map.of());
    }

    public static ObjectNode run(JsonNode turn) {
        String id = turn.required("turnId").asText();
        var status = turn.required("status").asText().toUpperCase(Locale.ROOT);
        if ("CANCELED".equals(status)) status = "CANCELLED";
        if ("CANCELING".equals(status)) status = "CANCELLING";
        if ("INTERRUPTED".equals(status)) status = "PAUSED";
        var view =
                object().put("runId", id)
                        .put("status", status)
                        .put("inputMessageId", turn.path("messageId").asText(id))
                        .put("inputRevision", turn.path("inputRevision").asInt(1))
                        .put("revision", turn.path("revision").asLong())
                        .put("cancellationRequested", "CANCELLING".equals(status));
        view.putObject("thread").put("threadId", turn.path("threadId").asText("main"));
        for (String key :
                List.of("operations", "steps", "remaining", "tokens", "modelCalls", "recovery"))
            if (turn.has(key)) view.set(key, turn.get(key));
        if (turn.hasNonNull("output"))
            view.putObject("output")
                    .putArray("content")
                    .addObject()
                    .put("type", "text")
                    .set("text", turn.get("output"));
        if (turn.hasNonNull("reason")) {
            if ("FAILED".equals(status)) view.set("error", turn.get("reason"));
            else view.putObject("waiting").set("key", turn.get("reason"));
        }
        return view;
    }

    public static ObjectNode snapshot(JsonNode snapshot) {
        var view = object();
        view.set("cursor", snapshot.required("cursor"));
        view.set("sequence", snapshot.required("sequence"));
        view.putObject("session").set("sessionId", snapshot.required("sessionId"));
        var runs = view.putArray("runs");
        var projection = view.putObject("projection");
        var messages = projection.putObject("messages");
        for (var t : snapshot.required("turns")) runs.add(run(t));
        for (var m : snapshot.required("messages")) {
            if ("tool".equals(m.path("role").asText())) continue;
            String id = m.required("messageId").asText();
            var entry = messages.putObject(id);
            entry.setAll((ObjectNode) m);
            entry.put("runId", m.required("turnId").asText()).put("complete", true);
            entry.putObject("message")
                    .put("id", id)
                    .put("role", m.required("role").asText())
                    .put("status", "completed")
                    .putArray("content")
                    .addObject()
                    .put("type", "text")
                    .set("text", m.required("text"));
        }
        var tools = projection.putObject("tools");
        for (var tool : snapshot.required("tools")) {
            String id = tool.required("executionId").asText();
            tools.putObject(id)
                    .put("eventId", id)
                    .put("sequence", snapshot.required("sequence").asText())
                    .put("type", "tool." + tool.required("status").asText())
                    .put("runId", tool.required("turnId").asText())
                    .set("data", tool);
        }
        var threads = projection.putObject("threads");
        for (var thread : snapshot.required("threads"))
            threads.set(thread.required("threadId").asText(), thread);
        var interactions = projection.putObject("interactions");
        for (var item : snapshot.required("interactions")) {
            if (!"approval".equals(item.path("status").asText())) continue;
            String id = item.required("interactionId").asText();
            interactions
                    .putObject(id)
                    .put("id", id)
                    .put("kind", "confirmation")
                    .put("status", "pending")
                    .put("requestId", item.required("executionId").asText())
                    .put("runId", item.required("turnId").asText())
                    .putObject("call")
                    .put("name", item.required("name").asText())
                    .set("arguments", item.path("args"));
        }
        return view;
    }

    public static JsonNode events(JsonNode page) {
        var result = object();
        var items = result.putArray("events");
        for (var original : page.required("events")) {
            var event = (ObjectNode) original.deepCopy();
            event.set("sequence", original.required("seq"));
            event.put("eventId", original.required("cursor").asText()).put("schemaVersion", "1");
            event.putObject("session").set("sessionId", original.required("sessionId"));
            if (original.has("turnId")) event.set("runId", original.get("turnId"));
            String type = event.path("type").asText();
            if (type.startsWith("turn.")) event.put("type", "run." + type.substring(5));
            items.add(event);
        }
        if (page.hasNonNull("previewPosition")) {
            result.set("previewPosition", page.get("previewPosition"));
            var previews = result.putArray("previews");
            for (var preview : page.path("previews")) {
                var event = previews.addObject().put("type", "message.delta");
                event.set("turnId", preview.required("turnId"));
                event.set("threadId", preview.required("threadId"));
                event.set("runId", preview.required("turnId"));
                var data = event.putObject("data");
                for (String field : List.of("messageId", "text", "attempt", "revision"))
                    data.set(field, preview.required(field));
            }
        }
        result.set("cursor", page.required("cursor"));
        result.set("hasMore", page.required("hasMore"));
        result.set("highWatermark", page.required("highWatermark"));
        return result;
    }
}
