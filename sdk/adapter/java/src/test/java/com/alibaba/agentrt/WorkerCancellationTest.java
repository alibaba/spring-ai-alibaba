package com.alibaba.agentrt;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class WorkerCancellationTest {
    @Test
    void losingTheTurnCancelsTheProviderAndReturnsToPolling() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        var commits = new AtomicInteger();
        var active = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var polledAgain = new CountDownLatch(1);
        server.createContext("/v1/worker/", exchange -> {
            var reply = Wire.object();
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/capabilities")) reply.put("leaseMs", 300);
            if (path.endsWith("/claim")) {
                if (calls.getAndIncrement() == 0)
                    reply.putObject("work").put("phase", "model").put("epoch", 1).put("revision", 1)
                            .put("turnId", "t").put("sessionId", "s").put("threadId", "main").put("runId", "one");
                else polledAgain.countDown();
            }
            if (path.endsWith("/renew")) reply.put("stop", active.getCount() == 0);
            if (path.endsWith("/commit")) commits.incrementAndGet();
            byte[] bytes = Wire.encode(reply).getBytes();
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        var client = new AgentClient("http://127.0.0.1:" + server.getAddress().getPort(), () -> "worker");
        HarnessAdapter adapter = (work, emit) -> {
            active.countDown();
            try {
                Thread.sleep(30000);
            } catch (InterruptedException ex) {
                interrupted.countDown();
            }
            return Wire.object().put("kind", "decision");
        };
        try (var worker = new WorkerHost(client, adapter).start("spring-ai", "1")) {
            assertTrue(interrupted.await(10, TimeUnit.SECONDS));
            assertTrue(polledAgain.await(10, TimeUnit.SECONDS));
            assertTrue(worker.isRunning());
            assertEquals(0, commits.get());
        } finally {
            server.stop(0);
        }
    }
}
