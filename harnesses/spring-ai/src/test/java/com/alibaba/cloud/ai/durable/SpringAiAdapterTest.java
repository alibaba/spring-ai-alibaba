package com.alibaba.cloud.ai.durable;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.chat.model.Generation;

class SpringAiAdapterTest {
    @Test
    void passesExecutionIdentityOutsideModelArguments() throws Exception {
        ToolCallback callback = new ToolCallback() {
            public ToolDefinition getToolDefinition() { return ToolDefinition.builder()
                    .name("act").description("act").inputSchema("{}").build(); }
            public String call(String input) { throw new AssertionError("missing context"); }
            public String call(String input, ToolContext toolContext) {
                assertEquals("{}", input);
                assertEquals("stable", toolContext.getContext().get("executionId"));
                assertEquals("second", toolContext.getContext().get("attemptId"));
                assertEquals("t", toolContext.getContext().get("turnId"));
                return "ok";
            }
        };
        var adapter = new SpringAiAdapter(prompt -> { throw new AssertionError(); }, Map.of("act", callback), false);
        var work = Wire.object().put("sessionId", "s").put("threadId", "main").put("turnId", "t").put("phase","tools");
        work.putObject("definition");
        work.putObject("checkpoint");
        work.putArray("locals").addObject().put("name", "act").put("callId", "c")
                .put("executionId","stable").put("attemptId","second").putObject("args");
        assertEquals("ok", adapter.step(work, s -> {}).at("/results/0/result").asText());
    }

    @Test
    void directProgramUsesFrozenPromptAndDefinitionInsteadOfOldCheckpoint() throws Exception {
        ChatModel model = prompt -> {
            assertEquals(List.of("instructions", "frozen"), prompt.getInstructions().stream()
                    .map(message -> message.getText()).toList());
            return new ChatResponse(List.of(new Generation(new AssistantMessage("answer"))));
        };
        var agent = DurableProgram.define("a", "v1", "spring-ai", "1",
                ctx -> ctx.generate("answer", "frozen").decision().path("text").asText(),
                new SpringAiAdapter(model, Map.of(), false));
        var work = Wire.object().put("phase", "ready").put("input", "original");
        work.putObject("checkpoint");
        work.putObject("appState");
        work.putObject("definition").put("id", "a").put("version", "v1").put("harness", "spring-ai")
                .put("stateVersion", "1").put("instructions", "instructions");
        var request = agent.step(work, s -> {});
        work.set("modelInput", request.required("modelInput"));
        work.withArray("/checkpoint/messages").addObject().put("role", "user").put("text", "stale");
        var result = agent.step(work.put("phase", "model"), s -> {});
        assertEquals("answer", result.at("/decision/text").asText());
    }

    @Test
    void chatClientPreservesAdvisorsAndStopsBeforeToolExecution() throws Exception {
        var hooks = new AtomicInteger();
        var requests = new AtomicInteger();
        CallAdvisor observer = new CallAdvisor() {
            public String getName() {return "observer";}
            public int getOrder() {return 0;}
            public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
                hooks.incrementAndGet();
                return chain.nextCall(request);
            }
        };
        ChatModel model = prompt -> {
            if(requests.incrementAndGet()==1){
                var response = AssistantMessage.builder().content("").toolCalls(List.of(
                    new AssistantMessage.ToolCall("a","function","inspect","{}"),
                    new AssistantMessage.ToolCall("b","function","inspect","{}"))).build();
                return new ChatResponse(List.of(new Generation(response)));
            }
            var ids = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance)
                    .map(ToolResponseMessage.class::cast).flatMap(m->m.getResponses().stream())
                    .map(ToolResponseMessage.ToolResponse::id).toList();
            assertEquals(List.of("a","b"),ids);
            return new ChatResponse(List.of(new Generation(new AssistantMessage("done"))));
        };
        var work=Wire.object().put("turnId","t").put("input","hello");
        work.putObject("checkpoint");
        work.putObject("definition").put("version","v1").putArray("tools").addObject()
                .put("name","inspect").put("description","inspect").put("route","hands")
                .putObject("schema").put("type","object");
        for (var phase : List.of("ready","model","apply","ready","model")) {
            work.put("phase",phase);
            if ("apply".equals(phase))
                for(String id:List.of("b","a"))work.withArray("outcomes").addObject()
                        .put("callId",id).put("name","inspect").put("resultId",id).put("result",id);
            var adapter = new SpringAiAdapter(model,Map.of(),false,(o,w)->{},List.of(observer));
            var cmd = adapter.step(work,x->{});
            work.set("checkpoint",Wire.JSON.readTree(cmd.required("checkpoint").toString()));
        }
        assertEquals(2,requests.get());
        assertEquals(2,hooks.get());
    }
}
