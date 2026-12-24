package com.alibaba.agentrt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Duration;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

public final class ManagedExample extends RecoveryExample {
    public static void main(String[] args) throws Exception {
        new ManagedExample().run("spring-ai", args);
    }

    @Tool(description = "Inspect the workspace")
    public String inspect(ToolContext ctx) {
        var fields = ctx.getContext();
        return RecoveryExample.inspect((String) fields.get("executionId"),
                (ObjectNode) fields.get("business"), (ObjectNode) fields.get("appState"));
    }

    private static ChatClient.ChatClientRequestSpec prompt(AnnotationConfigApplicationContext context) {
        return context.getBean("reviewClient", ChatClient.class).prompt(QUESTION)
                .advisors(a -> a.param(DurableTurnAdvisor.SESSION, SESSION)
                        .param(DurableTurnAdvisor.REQUEST, REQUEST)
                        .param(DurableTurnAdvisor.BUSINESS, Wire.object().put("project", "docs")));
    }

    @Override
    ManagedTurn start(AnnotationConfigApplicationContext context, LocalAppServer server,
            Path home, boolean resume) throws Exception {
        properties(context, server, "agentrt.durable", Map.of(
                "agentrt.durable.clients", "reviewClient",
                "agentrt.durable.model-bean", "provider",
                "agentrt.durable.tool-beans", "reviewTools"));
        context.registerBean("reviewTools", ManagedExample.class);
        context.registerBean("provider", ChatModel.class, () -> provider(resume));
        ChatModel direct = request -> new ChatResponse(List.of(new Generation(new AssistantMessage("direct"))));
        context.registerBean("reviewClient", ChatClient.class, () -> ChatClient.create(direct));
        context.registerBean("ordinaryClient", ChatClient.class, () -> ChatClient.create(direct));
        context.register(DurableAutoConfiguration.class);
        context.refresh();
        if (!"direct".equals(context.getBean("ordinaryClient", ChatClient.class).prompt("test").call().content()))
            throw new IllegalStateException("Unselected ChatClient was intercepted");
        var submitted = new CompletableFuture<ManagedTurn>();
        Consumer<ManagedTurn> onReceipt = submitted::complete;
        var listener = prompt(context).advisors(a -> a.param(DurableTurnAdvisor.RECEIPT, onReceipt))
                .stream().chatClientResponse().subscribe(event -> {}, submitted::completeExceptionally);
        try {
            return submitted.get(8, TimeUnit.SECONDS);
        } finally {
            listener.dispose(); // Leave the Turn running.
        }
    }

    @Override
    String answer(AnnotationConfigApplicationContext context) {
        return prompt(context).stream().content().collectList()
                .map(parts -> String.join("", parts)).block(Duration.ofSeconds(15));
    }

    private static ChatModel provider(boolean resume) {
        return prompt -> {
            if (!resume) {
                var tool = new AssistantMessage.ToolCall("a", "function", "inspect", "{}");
                return new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("").toolCalls(List.of(tool)).build())));
            }
            boolean applied = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                    .map(ToolResponseMessage.class::cast).flatMap(m -> m.getResponses().stream())
                    .anyMatch(r -> r.id().equals("a") && r.responseData().contains("checked docs"));
            if (!applied) throw new IllegalStateException("Decision was not restored");
            return new ChatResponse(List.of(new Generation(new AssistantMessage("done"))));
        };
    }
}
