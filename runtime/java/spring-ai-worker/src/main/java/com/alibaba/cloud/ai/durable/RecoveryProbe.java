package com.alibaba.cloud.ai.durable;

import static com.alibaba.cloud.ai.durable.Wire.*;

import com.fasterxml.jackson.databind.node.ArrayNode;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.nio.file.Path;
import java.util.List;

/** Run write and resume in different JVMs to exercise the adapter's serialization boundary. */
public final class RecoveryProbe {
    public static void main(String[] args) throws Exception {
        var file = Path.of(args[1]).toFile();
        if ("write".equals(args[0])) {
            var calls = List.of(new AssistantMessage.ToolCall("C17", "function", "build", "{}"));
            var assistant =
                    AssistantMessage.builder()
                            .content("")
                            .toolCalls(calls)
                            .properties(java.util.Map.of("provider", "proof-17"))
                            .build();
            var checkpoint = object().put("turnId", "T42").put("definitionVersion", "v1");
            checkpoint.putObject("bindings").put("build", "ci");
            var history = checkpoint.putArray("messages");
            history.addObject().put("role", "user").put("text", "Build");
            history.add(SpringMessages.decision(assistant));
            JSON.writeValue(file, checkpoint);
            return;
        }
        var checkpoint = JSON.readTree(file);
        var history = (ArrayNode) checkpoint.required("messages");
        var results = JSON.createArrayNode();
        results.addObject().put("name", "build").put("callId", "C17").put("result", "R5");
        SpringMessages.apply(history, results);
        var messages = new Prompt(SpringMessages.restore(history)).getInstructions();
        var response = (ToolResponseMessage) messages.get(2);
        if (messages.size() != 3
                || !checkpoint.at("/bindings/build").asText().equals("ci")
                || !messages.get(1).getMetadata().get("provider").toString().contains("proof-17")
                || !response.getResponses().get(0).id().equals("C17")
                || !response.getResponses().get(0).responseData().contains("R5"))
            throw new AssertionError();
        System.out.println(JSON.writeValueAsString(checkpoint));
    }
}
