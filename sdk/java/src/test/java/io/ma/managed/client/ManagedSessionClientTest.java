/*
 * Copyright 2024-2026 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *     http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.ma.managed.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ManagedSessionClientTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer server;
    private ManagedSessionClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        client =
                ServiceClient.builder("http://127.0.0.1:" + server.getAddress().getPort())
                        .apiKey("caller")
                        .build()
                        .managedSessions();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void submitsCanonicalInputWithCallerAndStableRequestIdentity() throws Exception {
        var requests = new ArrayList<String>();
        server.createContext(
                "/",
                exchange -> {
                    assertEquals("/v1/sessions/s/requests", exchange.getRequestURI().getPath());
                    assertEquals("caller", exchange.getRequestHeaders().getFirst("X-API-Key"));
                    assertEquals(
                            "stable", exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                    requests.add(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    StandardCharsets.UTF_8));
                    respond(exchange, "{\"requestId\":\"stable\",\"runId\":\"r\"}");
                });
        assertEquals(
                "r",
                client.submit("s", JSON.valueToTree("hello"), 20, "stable").path("runId").asText());
        client.submit("s", JSON.valueToTree("hello"), 20, "stable");
        assertEquals(requests.get(0), requests.get(1));
        assertEquals("submit", JSON.readTree(requests.get(0)).path("operation").asText());
        assertEquals(
                "hello", JSON.readTree(requests.get(0)).path("payload").path("input").asText());
    }

    @Test
    void failedRunIsReturnedWithoutInventingSuccessOrCancellation() throws Exception {
        server.createContext(
                "/",
                exchange ->
                        respond(
                                exchange,
                                "{\"session\":{\"namespace\":\"n\",\"sessionId\":\"s\"},\"runId\":\"r\",\"status\":\"FAILED\",\"error\":\"provider"
                                    + " failure\"}"));
        assertEquals(
                "FAILED", client.awaitRun("s", "r", Duration.ofSeconds(1)).path("status").asText());
        assertThrows(IOException.class, () -> client.awaitRun("other", "r", Duration.ofSeconds(1)));
    }

    @Test
    void streamCarriesResumeCursorAndAcceptsDurableEnvelope() throws Exception {
        server.createContext(
                "/",
                exchange -> {
                    assertEquals(
                            "cursor-previous",
                            exchange.getRequestHeaders().getFirst("Last-Event-ID"));
                    byte[] data =
                            ("id: cursor-next\n"
                                 + "event: run.completed\n"
                                 + "data:"
                                 + " {\"schemaVersion\":\"1\",\"eventId\":\"event\",\"sequence\":\"2\",\"cursor\":\"cursor-next\",\"session\":{\"sessionId\":\"s\"},\"type\":\"run.completed\",\"data\":{}}\n\n")
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                    exchange.close();
                });
        try (var stream = client.stream("s", "cursor-previous")) {
            assertEquals("cursor-next", stream.nextEvent().path("cursor").asText());
            assertNull(stream.nextEvent());
        }
    }

    @Test
    void streamRejectsNumericSequenceInsteadOfCoercingIt() throws Exception {
        server.createContext(
                "/",
                exchange -> {
                    byte[] data =
                            ("data:"
                                 + " {\"schemaVersion\":\"1\",\"eventId\":\"e\",\"session\":{\"sessionId\":\"s\"},\"sequence\":9007199254740993,\"cursor\":\"next\",\"type\":\"run.succeeded\"}\n\n")
                                    .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, data.length);
                    exchange.getResponseBody().write(data);
                    exchange.close();
                });
        try (var stream = client.stream("s", "previous")) {
            assertThrows(IOException.class, stream::nextEvent);
        }
    }

    @Test
    void checkpointsAndApprovalsUseOneCommandEndpoint() throws Exception {
        var operations = new ArrayList<String>();
        server.createContext(
                "/",
                exchange -> {
                    var body = JSON.readTree(exchange.getRequestBody());
                    operations.add(body.path("operation").asText());
                    if (body.path("operation").asText().equals("respond"))
                        assertTrue(body.path("payload").path("response").asBoolean());
                    respond(exchange, "{}");
                });
        client.respond("s", "r", "interaction-id", true, "respond");
        client.restore("s", 8, 14, "restore");
        client.fork("s", 8, "fork");
        assertEquals(List.of("respond", "restore", "fork"), operations);
    }

    @Test
    void cursorExpiryDuringStreamingRequiresAFreshSnapshot() throws Exception {
        server.createContext(
                "/",
                exchange -> {
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, 0);
                    exchange.getResponseBody()
                            .write("event: resync\ndata: {}\n\n".getBytes(StandardCharsets.UTF_8));
                    exchange.close();
                });
        try (var stream = client.stream("s", "previous")) {
            assertTrue(
                    assertThrows(IOException.class, stream::nextEvent)
                            .getMessage()
                            .contains("fresh snapshot"));
        }
    }

    @Test
    void reconcilesAcceptedSubmitOnceAfterLostResponse() throws Exception {
        var operations = new ArrayList<String>();
        server.createContext(
                "/",
                exchange -> {
                    var body = JSON.readTree(exchange.getRequestBody());
                    String op = body.path("operation").asText();
                    operations.add(op);
                    if ("submit".equals(op)) {
                        exchange.sendResponseHeaders(502, -1);
                        exchange.close();
                        return;
                    }
                    assertEquals("stable", body.path("payload").path("requestId").asText());
                    respond(
                            exchange,
                            "{\"status\":\"applied\",\"result\":{\"requestId\":\"stable\",\"runId\":\"r1\"}}");
                });
        assertEquals(
                "r1",
                client.submit("s", JSON.valueToTree("hello"), 5, "stable").path("runId").asText());
        assertEquals(List.of("submit", "receipt"), operations);
    }

    @Test
    void resourcesPreservePersonalScopeAndMemoryRevision() throws Exception {
        var resources =
                ServiceClient.builder("http://127.0.0.1:" + server.getAddress().getPort())
                        .apiToken("personal")
                        .tenant("dev")
                        .namespace("alice")
                        .build()
                        .managedResources();
        var paths = new ArrayList<String>();
        server.createContext(
                "/",
                exchange -> {
                    paths.add(exchange.getRequestURI().getRawPath());
                    assertEquals(
                            "Bearer personal",
                            exchange.getRequestHeaders().getFirst("Authorization"));
                    assertEquals(
                            "alice",
                            exchange.getRequestHeaders().getFirst("X-Managed-Agents-Namespace"));
                    var body = JSON.readTree(exchange.getRequestBody());
                    if ("PUT".equals(exchange.getRequestMethod())) {
                        assertEquals(3, body.path("expectedVersion").asInt());
                    } else {
                        assertTrue(body.path("personalDefaults").asBoolean());
                        assertEquals("alice", body.path("namespace").asText());
                    }
                    respond(exchange, "{}");
                });
        resources.ensurePersonalAgent("My Agent", "default", "initial");
        resources.putMemory("store", "notes/team name.md", "ok", 3, "save");
        assertEquals(
                List.of("/api/v1/agents", "/api/memory-stores/store/memories/notes/team%20name.md"),
                paths);
        assertThrows(IllegalArgumentException.class, () -> resources.memory("store", "../path"));
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
