package com.alibaba.agentrt;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class DurableStarterTest {
    @Test
    void typedAgentsPollOnlyTheirOwnRoutesWithoutAGenericModel() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Set<String> claims = ConcurrentHashMap.newKeySet();
        var ready = new CountDownLatch(2);
        server.createContext("/v1/worker/", exchange -> {
            var request = Wire.decode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            var reply = Wire.object();
            if (exchange.getRequestURI().getPath().endsWith("/claim")) {
                String key = request.path("agentId").asText() + "/" + request.path("definitionVersion").asText()
                        + "/" + request.path("harness").asText() + "/" + request.path("stateVersion").asText();
                if (claims.add(key)) ready.countDown();
            } else reply.put("leaseMs", 3000);
            byte[] bytes = Wire.encode(reply).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
        });
        server.start();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                    "agentrt.durable.endpoint", "http://127.0.0.1:" + server.getAddress().getPort(),
                    "agentrt.durable.worker-token", "worker")));
            for (var name : Set.of("one", "two"))
                context.registerBean(name, DurableAgent.class,
                        () -> DurableProgram.define(name, "v1", "typed", "state", ctx -> ctx.input()));
            context.register(DurableAutoConfiguration.class);
            context.refresh();
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            assertEquals(Set.of("one/v1/typed/state", "two/v1/typed/state"), claims);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void autoConfiguredClientAndTerminalTextAdvisorUseTheOriginalReceipt() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var submitted = new AtomicReference<String>();
        var calls = new AtomicInteger();
        server.createContext(
                "/v1/session/",
                exchange -> {
                    var body =
                            Wire.decode(
                                    new String(
                                            exchange.getRequestBody().readAllBytes(),
                                            StandardCharsets.UTF_8));
                    var reply = Wire.object();
                    if ("Bearer local-test"
                                    .equals(exchange.getRequestHeaders().getFirst("Authorization"))
                            && "conversation".equals(body.path("sessionId").asText())) {
                        calls.incrementAndGet();
                        if (exchange.getRequestURI().getPath().endsWith("/submit")) {
                            submitted.set(body.path("requestId").asText());
                            reply.put("turnId", "original");
                        } else if ("original".equals(body.path("turnId").asText())) {
                            reply.put("status", "succeeded").put("output", "done");
                        }
                    }
                    byte[] bytes = Wire.encode(reply).getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (var stream = exchange.getResponseBody()) {
                        stream.write(bytes);
                    }
                });
        server.start();
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(
                            new MapPropertySource(
                                    "test",
                                    Map.of(
                                            "agentrt.durable.endpoint",
                                            "http://127.0.0.1:" + server.getAddress().getPort(),
                                            "agentrt.durable.token",
                                            "local-test")));
            context.register(DurableAutoConfiguration.class);
            context.refresh();
            assertTrue(context.getBeansOfType(DurableLifecycle.class).isEmpty());
            var advisor =
                    new DurableTurnAdvisor(
                            context.getBean(AgentClient.class), Duration.ofSeconds(3));
            var prompt = new Prompt("question");
            assertThrows(
                    IllegalArgumentException.class,
                    () -> advisor.adviseCall(new ChatClientRequest(prompt, Map.of()), null));
            var receipt =
                    advisor.adviseCall(
                            new ChatClientRequest(
                                    prompt,
                                    Map.of(
                                            DurableTurnAdvisor.SESSION,
                                            "conversation",
                                            DurableTurnAdvisor.REQUEST,
                                            "stable")),
                            null);
            assertEquals("original", receipt.context().get("agentrt.turnId"));
            assertEquals("done", receipt.chatResponse().getResult().getOutput().getText());
            assertEquals("stable", submitted.get());
            assertEquals(2, calls.get());
        } finally {
            server.stop(0);
        }
    }
}
