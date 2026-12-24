package com.alibaba.agentrt;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

class HandsWorkerTest {
    @Test
    void savedReceiptSurvivesRestartAndUnverifiedActionsNeverRunTwice(@TempDir Path directory) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/execution/renew", exchange -> {
            byte[] bytes = Wire.encode(Wire.object().put("admission", "allowed")).getBytes();
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        Path database = directory.resolve("receipts.db");
        var invoked = new AtomicInteger();
        HandsWorker.Tool tool = job -> {
            invoked.incrementAndGet();
            if ("unknown".equals(job.executionId())) throw new IllegalStateException("Lost response");
            return Wire.object().put("id", job.executionId());
        };
        var job = Wire.object().put("target", "java-tools").put("sessionId", "s").put("turnId", "t")
                .put("subject", "user").put("executionId", "done").put("name", "inspect").put("action", "start");
        job.putObject("binding").put("workspace", "project");
        job.putObject("args");
        var stop = new AtomicBoolean();
        try {
            try (var host = new HandsWorker(url, () -> "worker", database, "project", null, Map.of("inspect", tool))) {
                assertEquals("done", host.execute(job, Wire.object(), stop).at("/result/id").asText());
                job.put("executionId", "unknown");
                assertEquals("unknown", host.execute(job, Wire.object(), stop).path("status").asText());
            }
            try (var host = new HandsWorker(url, () -> "worker", database, "project", null, Map.of("inspect", tool))) {
                assertEquals("unknown", host.execute(job, Wire.object(), stop).path("status").asText());
                job.put("executionId", "done").put("action", "recover");
                assertEquals("done", host.execute(job, Wire.object(), stop).at("/result/id").asText());
                job.put("subject", "another-user");
                assertEquals("unknown", host.execute(job, Wire.object(), stop).path("status").asText());
                job.put("action", "start").putObject("binding").put("workspace", "other");
                assertEquals("failed", host.execute(job, Wire.object(), stop).path("status").asText());
                assertEquals(2, invoked.get());
            }
        } finally {
            server.stop(0);
        }
    }
}
