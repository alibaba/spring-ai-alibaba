package com.alibaba.agentrt;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import java.util.function.Function;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.Toolkit;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

public final class ManagedExample extends RecoveryExample {
    public static void main(String[] args) throws Exception {
        new ManagedExample().run("agentscope-harness", args);
    }

    @Tool(description = "Inspect the workspace")
    public String inspect(RuntimeContext context) {
        ObjectNode state = context.get("appState");
        if (!state.path("prepared").asBoolean() || context.get("workspace") == null)
            throw new IllegalStateException("Missing middleware state or workspace binding");
        return RecoveryExample.inspect(context.get("executionId"), context.get("business"), state);
    }

    private static Msg request() {
        return Msg.builderForRole(MsgRole.USER).id(REQUEST).textContent(QUESTION).build();
    }

    @Override
    ManagedTurn start(AnnotationConfigApplicationContext context, LocalAppServer server,
            Path home, boolean resume) {
        properties(context, server, "agentrt.agentscope", Map.of("agentrt.agentscope.workspace", home.toString()));
        context.registerBean(Model.class, () -> provider(resume));
        context.registerBean(MiddlewareBase.class, () -> new MiddlewareBase() {
            @Override
            public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext ctx, ModelCallInput input,
                    Function<ModelCallInput, Flux<AgentEvent>> next) {
                ObjectNode state = ctx.get("appState");
                if (resume && !state.has("lastExecutionId"))
                    throw new IllegalStateException("Missing business state");
                state.put("prepared", true);
                return next.apply(input);
            }
        });
        context.registerBean(Toolkit.class, () -> {
            var toolkit = new Toolkit();
            toolkit.registerTool(new ManagedExample());
            return toolkit;
        });
        context.register(ScopeAutoConfiguration.class);
        context.refresh();
        var agent = context.getBean(DurableScopeAgent.class);
        return agent.session(SESSION).submit(request(), null).block(Duration.ofSeconds(8));
    }

    @Override
    String answer(AnnotationConfigApplicationContext context) {
        var agent = context.getBean(DurableScopeAgent.class);
        return agent.session(SESSION).call(request()).block(Duration.ofSeconds(15)).getTextContent();
    }

    private static Model provider(boolean resume) {
        return new Model() {
            public String getModelName() { return "fixture"; }
            public Flux<ChatResponse> stream(List<Msg> input, List<ToolSchema> tools, GenerateOptions opts) {
                if (!resume) return Flux.just(ChatResponse.builder().content(List.of(
                        new ToolUseBlock("a", "inspect", Map.of()),
                        new ToolUseBlock("b", "inspect", Map.of()))).build());
                var ids = input.stream().flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
                        .map(ToolResultBlock::getId).toList();
                if (!ids.equals(List.of("a", "b"))) throw new IllegalStateException("Missing tool results");
                return Flux.just(ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("done").build())).build());
            }
        };
    }
}
