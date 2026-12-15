package com.alibaba.cloud.ai.durable;

import static com.alibaba.cloud.ai.durable.Wire.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse;
import org.springframework.ai.chat.messages.UserMessage;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** The persisted history is provider-neutral. Raw provider metadata stays private. */
public final class SpringMessages {
    private SpringMessages() {}

    public static List<Message> restore(ArrayNode history) throws IOException {
        var messages = new ArrayList<Message>();
        for (JsonNode item : history) {
            String text = item.path("text").asText("");
            switch (item.required("role").asText()) {
                case "system" -> messages.add(new SystemMessage(text));
                case "user" -> messages.add(new UserMessage(text));
                case "assistant" -> {
                    var calls = new ArrayList<ToolCall>();
                    for (var c : item.path("calls")) {
                        calls.add(
                                new ToolCall(
                                        c.required("callId").asText(),
                                        "function",
                                        c.required("name").asText(),
                                        JSON.writeValueAsString(c.required("args"))));
                    }
                    var builder = AssistantMessage.builder().content(text).toolCalls(calls);
                    if (item.has("provider"))
                        builder.properties(java.util.Map.of("provider", item.get("provider")));
                    messages.add(builder.build());
                }
                case "tool" -> {
                    var results = new ArrayList<ToolResponse>();
                    for (var r : item.required("results")) {
                        results.add(
                                new ToolResponse(
                                        r.required("callId").asText(),
                                        r.required("name").asText(),
                                        JSON.writeValueAsString(r.required("result"))));
                    }
                    messages.add(ToolResponseMessage.builder().responses(results).build());
                }
                default -> throw new IOException("Unsupported message type");
            }
        }
        return messages;
    }

    public static ObjectNode decision(AssistantMessage answer) throws IOException {
        ObjectNode frame =
                object().put("role", "assistant")
                        .put("text", answer.getText() == null ? "" : answer.getText());
        ArrayNode calls = frame.putArray("calls");
        for (ToolCall call : answer.getToolCalls()) {
            JsonNode args = JSON.readTree(call.arguments());
            if (args == null || !args.isObject()) throw new IOException("Invalid tool arguments");
            Wire.validate(args, 0);
            calls.addObject().put("callId", call.id()).put("name", call.name()).set("args", args);
        }
        if (answer.getMetadata().containsKey("provider")) {
            frame.set("provider", JSON.valueToTree(answer.getMetadata().get("provider")));
        }
        return frame;
    }

    public static void apply(ArrayNode history, JsonNode outcomes) throws IOException {
        if (history.isEmpty()
                || !"assistant".equals(history.get(history.size() - 1).path("role").asText()))
            throw new IOException("Missing pending assistant decision");
        var pending = history.get(history.size() - 1).required("calls");
        var byId = new HashMap<String, JsonNode>();
        for (var result : outcomes) {
            if (byId.put(result.required("callId").asText(), result) != null)
                throw new IOException("Duplicate result");
        }
        var frame = object().put("role", "tool");
        var ordered = frame.putArray("results");
        for (var call : pending) {
            var outcome = byId.remove(call.required("callId").asText());
            if (outcome == null || !call.required("name").equals(outcome.required("name")))
                throw new IOException("Result does not match original tool");
            ordered.add(outcome);
        }
        if (ordered.isEmpty() || !byId.isEmpty()) throw new IOException("Unexpected tool result");
        history.add(frame);
    }
}
