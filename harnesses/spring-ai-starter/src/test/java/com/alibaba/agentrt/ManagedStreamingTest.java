package com.alibaba.agentrt;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.prompt.Prompt;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

class ManagedStreamingTest {
    @Test
    void provisionalDeltasNeverDuplicateCommittedOutputOrCancelTheTask() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requestedPreview = new AtomicBoolean();
        var finished = new AtomicBoolean();
        var canceled = new AtomicBoolean();
        server.createContext("/v1/session/", exchange -> {
            var uri = exchange.getRequestURI();
            String path = uri.getPath();
            byte[] data;
            if (path.endsWith("/watch")) {
                requestedPreview.set(uri.getQuery().contains("preview=true")
                        && "first".equals(exchange.getRequestHeaders().getFirst("Last-Event-ID")));
                data = """
                        data: {"turnId":"other","type":"preview","text":"other"}

                        data: {"turnId":"t","type":"preview","text":"he"}

                        data: {"turnId":"t","type":"turn.succeeded","cursor":"second"}

                        """.getBytes(StandardCharsets.UTF_8);
                finished.set(true);
            } else {
                var reply = Wire.object();
                if (path.endsWith("/submit")) reply.put("turnId", "t");
                if (path.endsWith("/snapshot")) reply.put("cursor", "first");
                if (path.endsWith("/turn")) reply.put("status", finished.get() ? "succeeded" : "running")
                        .put("output", "hello");
                if (path.endsWith("/control")) canceled.set(true);
                data = Wire.encode(reply).getBytes(StandardCharsets.UTF_8);
            }
            exchange.sendResponseHeaders(200, data.length);
            try (var response = exchange.getResponseBody()) { response.write(data); }
        });
        server.start();
        try {
            var client = new AgentClient("http://127.0.0.1:" + server.getAddress().getPort(), () -> "user");
            var advisor = new DurableTurnAdvisor(client, Duration.ofSeconds(10));
            var receipt = new AtomicReference<ManagedTurn>();
            var request = new ChatClientRequest(new Prompt("hello"), Map.of(
                    DurableTurnAdvisor.SESSION, "s",
                    DurableTurnAdvisor.REQUEST, "r",
                    DurableTurnAdvisor.RECEIPT, (Consumer<ManagedTurn>) receipt::set));
            var events = advisor.adviseStream(request, null).collectList().block(Duration.ofSeconds(10));
            assertTrue(requestedPreview.get());
            assertEquals(2, events.size());
            assertTrue(events.get(0).context().containsKey(DurableTurnAdvisor.PREVIEW));
            assertEquals("", events.get(0).chatResponse().getResult().getOutput().getText());
            assertEquals("hello", events.get(1).chatResponse().getResult().getOutput().getText());
            assertFalse(canceled.get());
            assertEquals("t", receipt.get().id());
            // Reopening a completed receipt must not leak a session-wide watch or replay deltas.
            var done = new CompletableFuture<Thread>();
            var repeated = new AtomicBoolean();
            try (var follow = receipt.get().follow(null, answer -> {
                if (!done.complete(Thread.currentThread())) repeated.set(true);
            }, done::completeExceptionally)) {
                Thread reader = done.get(3, TimeUnit.SECONDS);
                reader.join(2000);
                assertFalse(reader.isAlive());
                assertFalse(repeated.get());
            }
            receipt.get().cancel();
            assertTrue(canceled.get());
        } finally {
            server.stop(0);
        }
    }
}
