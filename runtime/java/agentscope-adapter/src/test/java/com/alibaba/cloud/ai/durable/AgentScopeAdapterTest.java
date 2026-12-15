package com.alibaba.cloud.ai.durable;

import static org.junit.jupiter.api.Assertions.*;

import io.agentscope.core.message.*;
import io.agentscope.core.model.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.event.AgentEvent;
import java.util.function.Function;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.util.*;

class AgentScopeAdapterTest {
    @Test
    void modelReceivesOnlyTheExplicitProgramPrompt() throws Exception {
        Model model = new Model() {
            public String getModelName() { return "controlled"; }
            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                assertEquals(2, messages.size());
                assertEquals(MsgRole.SYSTEM, messages.get(0).getRole());
                assertEquals("frozen", messages.get(1).getFirstContentBlock(TextBlock.class).getText());
                return Flux.just(ChatResponse.builder()
                        .content(List.of(TextBlock.builder().text("answer").build())).build());
            }
        };
        var work = Wire.object().put("phase", "model").put("turnId", "t").put("input", "original");
        work.putObject("definition").put("instructions", "system");
        work.putObject("checkpoint").putArray("messages").addObject().put("role", "USER").put("text", "old");
        work.putObject("modelInput").put("programPrompt", "frozen");
        var result = new AgentScopeAdapter(model).step(work, s -> {});
        assertEquals("answer", result.at("/decision/text").asText());
    }

    @Test
    void reconstructNativeToolResult() throws Exception {
        Model model =
                new Model() {
                    public String getModelName() {
                        return "controlled";
                    }

                    public Flux<ChatResponse> stream(
                            List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                        ContentBlock response;
                        if (messages.get(messages.size() - 1).getRole() == MsgRole.TOOL) {
                            ToolResultBlock tool =
                                    messages.get(messages.size() - 1)
                                            .getFirstContentBlock(ToolResultBlock.class);
                            assertEquals("c1", tool.getId());
                            assertEquals("inspect", tool.getName());
                            response = TextBlock.builder().text("ready").build();
                        } else response = new ToolUseBlock("c1", "inspect", Map.of());
                        return Flux.just(ChatResponse.builder().content(List.of(response)).build());
                    }
                };
        var work = Wire.object().put("turnId", "t1").put("input", "help").put("phase", "ready");
        work.putObject("checkpoint");
        work.putObject("definition")
                .putArray("tools")
                .addObject()
                .put("name", "inspect")
                .put("description", "inspect")
                .putObject("schema")
                .put("type", "object");
        for (String phase : List.of("ready", "model", "apply", "ready", "model")) {
            work.put("phase", phase);
            if (phase.equals("apply"))
                work.putArray("outcomes")
                        .addObject()
                        .put("callId", "c1")
                        .put("name", "inspect")
                        .put("resultId", "r")
                        .put("result", 3);
            var cmd = new AgentScopeAdapter(model).step(work, s -> {});
            work.set("checkpoint", Wire.JSON.readTree(cmd.required("checkpoint").toString()));
        }
        assertEquals("ready", work.at("/checkpoint/messages/3/text").asText());
    }

    @Test
    void aReplacementCanPrepareContextWhileTheOldRunIsStillStopping(@TempDir Path root)
            throws Exception {
        var entered = new CountDownLatch(1);
        var release = Sinks.<Void>empty();
        var slow = new MiddlewareBase() {
            @Override
            public Flux<AgentEvent> onModelCall(
                    Agent agent, RuntimeContext context, ModelCallInput input,
                    Function<ModelCallInput, Flux<AgentEvent>> next) {
                entered.countDown();
                return release.asMono().thenMany(Flux.defer(() -> next.apply(input)));
            }
        };
        Model model = new Model() {
            public String getModelName() { return "context-only"; }

            public Flux<ChatResponse> stream(
                    List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                throw new AssertionError("Preparing context must not invoke the provider");
            }
        };
        var work = Wire.object().put("subject", "u").put("sessionId", "s")
                .put("threadId", "main").put("turnId", "t").put("runId", "old")
                .put("phase", "ready").put("input", "hello");
        work.putObject("checkpoint");
        work.putObject("definition").putArray("tools");
        var pool = Executors.newSingleThreadExecutor();
        try {
            var old = pool.submit(() ->
                    new HarnessAgentAdapter(model, root, List.of(slow)).step(work, s -> {}));
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                var next = new HarnessAgentAdapter(model, root, List.of())
                        .step(work.deepCopy().put("runId", "new"), s -> {});
                assertTrue(next.at("/modelInput/nativeMessages").asText().contains("hello"));
            } finally {
                release.tryEmitEmpty();
                old.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void nativeContextIsCapturedOnceAndTwoResultsSurviveReplacement(@TempDir Path root)
            throws Exception {
        var hooks = new AtomicInteger();
        var calls = new AtomicInteger();
        var hook = new MiddlewareBase() {
            @Override
            public Flux<AgentEvent> onModelCall(Agent agent, RuntimeContext context,
                    ModelCallInput input, Function<ModelCallInput,Flux<AgentEvent>> next) {
                hooks.incrementAndGet();
                return next.apply(input);
            }
        };
        Model model = new Model() {
            public String getModelName() { return "test"; }
            public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
                if (calls.incrementAndGet() == 1)
                    return Flux.just(ChatResponse.builder().content(List.of(
                            new ToolUseBlock("a", "inspect", Map.of()),
                            new ToolUseBlock("b", "inspect", Map.of()))).build());
                var ids = messages.stream().flatMap(m -> m.getContent().stream())
                        .filter(ToolResultBlock.class::isInstance).map(ToolResultBlock.class::cast)
                        .map(ToolResultBlock::getId).toList();
                assertEquals(List.of("a", "b"), ids);
                assertEquals(2, messages.stream().filter(m -> m.getRole() == MsgRole.TOOL).count());
                return Flux.just(ChatResponse.builder().content(List.of(TextBlock.builder().text("done").build())).build());
            }
        };
        var work=Wire.object().put("subject","u").put("sessionId","s").put("threadId","main")
                .put("runId","r1").put("turnId","t").put("input","hello");
        work.putObject("checkpoint");
        var binding=work.putObject("definition").putArray("tools").addObject()
                .put("name","inspect").put("route","hands");
        binding.putObject("schema").put("type","object");
        for (String phase : List.of("ready","model","apply","ready","model")) {
            work.put("phase",phase);
            if (phase.equals("apply")) {
                work.put("runId","r2");
                for(String id:List.of("a","b")) work.withArray("outcomes").addObject()
                        .put("callId",id).put("name","inspect").put("resultId",id).put("result",id);
            }
            var change = new HarnessAgentAdapter(model, root, List.of(hook)).step(work,s -> {});
            if(phase.equals("ready")) {
                assertTrue(change.at("/modelInput/nativeMessages").asText().contains("hello"));
                work.set("modelInput",change.get("modelInput"));
            }
            work.set("checkpoint",Wire.JSON.readTree(change.get("checkpoint").toString()));
        }
        assertEquals(2,calls.get());
        assertEquals(2,hooks.get());
        binding.put("route","local");
        assertThrows(IllegalArgumentException.class, () ->
                new HarnessAgentAdapter(model, root, List.of()).step(work,s -> {}));
    }
}
