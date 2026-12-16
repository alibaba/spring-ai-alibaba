/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.ma.managed.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.netty.channel.ChannelOption;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;

@SpringBootTest(
        classes = GatewayApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class GatewayUpstreamRecoveryTest {
    private static final AtomicReference<
                    BiFunction<HttpServerRequest, HttpServerResponse, Publisher<Void>>>
            HANDLER = new AtomicReference<>();
    private static final DisposableServer UPSTREAM =
            HttpServer.create()
                    .host("127.0.0.1")
                    .port(0)
                    .handle((request, response) -> HANDLER.get().apply(request, response))
                    .bindNow();

    private static final DisposableServer CONTROL =
            HttpServer.create()
                    .host("127.0.0.1")
                    .port(0)
                    .handle(
                            (request, response) ->
                                    response.sendString(Mono.just("control:" + describe(request))))
                    .bindNow();

    @Value("${local.server.port}")
    int port;

    private final HttpClient client = HttpClient.newHttpClient();
    private final AtomicInteger deliveries = new AtomicInteger();
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> keys = new CopyOnWriteArrayList<>();

    @DynamicPropertySource
    static void upstream(DynamicPropertyRegistry properties) {
        properties.add(
                "managed-agents.control-plane-url", () -> "http://127.0.0.1:" + CONTROL.port());
        properties.add(
                "managed-agents.agent-service-url", () -> "http://127.0.0.1:" + UPSTREAM.port());
    }

    @BeforeEach
    void reset() {
        HANDLER.set((request, response) -> response.status(404).send());
    }

    @AfterAll
    static void close() {
        UPSTREAM.disposeNow();
        CONTROL.disposeNow();
    }

    private static String describe(HttpServerRequest request) {
        var headers = request.requestHeaders();
        if (headers.names().stream()
                .anyMatch(name -> name.toLowerCase(Locale.ROOT).startsWith("x-managed-agents-")))
            return "private header leaked";
        return request.uri()
                + ":"
                + headers.get("Authorization")
                + ":"
                + headers.get("Last-Event-ID");
    }

    private HttpRequest get(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(8))
                .header("Authorization", "Bearer client")
                .header("Last-Event-ID", "12")
                .header("X-Managed-Agents-Internal-User", "ignored")
                .header("X-Managed-Agents-Internal-Environment", "ignored")
                .header("X-Managed-Agents-Internal-Token", "ignored")
                .header("X-Managed-Agents-Runtime-Token", "ignored")
                .header("X-Managed-Agents-Environment-Key", "ignored")
                .build();
    }

    @Test
    void oneEndpointSeparatesControlAndSessionTraffic() throws Exception {
        HANDLER.set(
                (request, response) -> response.sendString(Mono.just("data:" + describe(request))));
        for (String path :
                List.of(
                        "/",
                        "/personal",
                        "/api/auth/me",
                        "/api/agents",
                        "/api/sessions",
                        "/hooks/v1/automations/rule/trigger",
                        "/v1/sessions-other")) {
            assertThat(client.send(get(path), HttpResponse.BodyHandlers.ofString()).body())
                    .isEqualTo("control:" + path + ":Bearer client:12");
        }
        for (String path :
                List.of(
                        "/v1/sessions",
                        "/v1/sessions/s/turns",
                        "/v1/sessions/s/events?cursor=12")) {
            assertThat(client.send(get(path), HttpResponse.BodyHandlers.ofString()).body())
                    .isEqualTo("data:" + path + ":Bearer client:12");
        }
        for (String path :
                List.of(
                        "/internal",
                        "/api/internal/token",
                        "/api%2Finternal/token",
                        "/api//internal",
                        "/v1/sessions/%2E%2E/internal",
                        "/v1/tool-workers/environments",
                        "/actuator/gateway/routes")) {
            assertThat(client.send(get(path), HttpResponse.BodyHandlers.discarding()).statusCode())
                    .as(path)
                    .isEqualTo(404);
        }
    }

    @Test
    void liveSessionFlushesBeforeCompletionAndDisconnectCancelsUpstream() throws Exception {
        var closed = new AtomicInteger();
        HANDLER.set(
                (request, response) -> {
                    request.withConnection(
                            connection -> connection.onDispose(closed::incrementAndGet));
                    return response.sse()
                            .sendString(Flux.concat(Mono.just("data: first\n\n"), Mono.never()));
                });
        var firstLine =
                client.sendAsync(
                                get("/v1/sessions/s/events/stream"),
                                HttpResponse.BodyHandlers.ofLines())
                        .thenApplyAsync(
                                result -> {
                                    try (var lines = result.body()) {
                                        return lines.findFirst();
                                    }
                                });
        assertThat(firstLine.get(8, TimeUnit.SECONDS)).hasValue("data: first");
        await().atMost(Duration.ofSeconds(4)).untilAtomic(closed, Matchers.greaterThan(0));
    }

    @Test
    void responseLostAfterCreationReplaysSameBodyAndKeyWithoutCreatingAnotherSession()
            throws Exception {
        var sessions = new ConcurrentHashMap<String, String>();
        HANDLER.set(
                (request, response) ->
                        request.receive()
                                .aggregate()
                                .asString()
                                .flatMap(
                                        body -> {
                                            int delivery = deliveries.incrementAndGet();
                                            bodies.add(body);
                                            String key =
                                                    request.requestHeaders().get("Idempotency-Key");
                                            keys.add(key);
                                            String id =
                                                    sessions.computeIfAbsent(
                                                            key, ignored -> "session-one");
                                            assertThat(
                                                            request.requestHeaders()
                                                                    .get(
                                                                            "X-Managed-Agents-Internal-Token"))
                                                    .isNull();
                                            if (delivery == 1) return disconnect(request);
                                            return response.status(201)
                                                    .sendString(Mono.just(id))
                                                    .then();
                                        }));
        String body = "{\"agent\":\"agent-one\",\"title\":\"same request\"}";
        var response = post("/v1/sessions", "stable-key", body);
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.body()).isEqualTo("session-one");
        assertThat(deliveries).hasValue(2);
        assertThat(bodies).containsExactly(body, body);
        assertThat(keys).containsExactly("stable-key", "stable-key");
        assertThat(sessions).hasSize(1);
    }

    @Test
    void resetWithoutIdempotencyKeyReturnsStructured502AndDoesNotReplay() throws Exception {
        failingUpstream();
        var response = post("/v1/sessions", null, "{\"agent\":\"one\"}");
        assertFailure(response);
        assertThat(deliveries).hasValue(1);
    }

    @Test
    void persistentResetsStopAfterOneRetry() throws Exception {
        failingUpstream();
        assertFailure(post("/v1/sessions", "stable-key", "{}"));
        assertThat(deliveries).hasValue(2);
    }

    @Test
    void business500KeepsItsOriginalStatusAndBodyWithoutReplay() throws Exception {
        HANDLER.set(
                (request, response) ->
                        request.receive()
                                .aggregate()
                                .asString()
                                .flatMap(
                                        body -> {
                                            deliveries.incrementAndGet();
                                            return response.status(500)
                                                    .sendString(Mono.just("backend-error"))
                                                    .then();
                                        }));
        var response = post("/v1/sessions", "stable-key", "{}");
        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(response.body()).isEqualTo("backend-error");
        assertThat(deliveries).hasValue(1);
    }

    @Test
    void keyedTurnRequestsAreNotReplayed() throws Exception {
        failingUpstream();
        assertFailure(post("/v1/sessions/one/turns", "turn-key", "{}"));
        assertThat(deliveries).hasValue(1);
    }

    @Test
    void chunkedRequestsKeepStreamingAndAreNotReplayed() throws Exception {
        failingUpstream();
        var request =
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/sessions"))
                        .timeout(Duration.ofSeconds(10))
                        .header("Idempotency-Key", "stable-key")
                        .POST(
                                HttpRequest.BodyPublishers.ofInputStream(
                                        () ->
                                                new ByteArrayInputStream(
                                                        "{}".getBytes(StandardCharsets.UTF_8))))
                        .build();
        assertFailure(client.send(request, HttpResponse.BodyHandlers.ofString()));
        assertThat(deliveries).hasValue(1);
    }

    @Test
    void largeBodiesKeepStreamingAndAreNotReplayed() throws Exception {
        failingUpstream();
        assertFailure(post("/v1/sessions", "stable-key", "x".repeat(2 * 1024 * 1024 + 1)));
        assertThat(deliveries).hasValue(1);
    }

    @Test
    void idleUpstreamConnectionsAreEvictedWithoutAnotherRequest() throws Exception {
        var closed = new AtomicInteger();
        HANDLER.set(
                (request, response) -> {
                    request.withConnection(
                            connection ->
                                    connection
                                            .onDispose()
                                            .subscribe(
                                                    ignored -> {},
                                                    ignored -> {},
                                                    closed::incrementAndGet));
                    return request.receive()
                            .aggregate()
                            .asString()
                            .flatMap(body -> response.sendString(Mono.just("ok")).then());
                });
        assertThat(post("/v1/sessions", null, "{}").body()).isEqualTo("ok");
        await().atMost(Duration.ofSeconds(9)).untilAtomic(closed, Matchers.greaterThan(0));
    }

    private void failingUpstream() {
        HANDLER.set(
                (request, response) ->
                        request.receive()
                                .aggregate()
                                .asString()
                                .flatMap(
                                        body -> {
                                            deliveries.incrementAndGet();
                                            return disconnect(request);
                                        }));
    }

    private static Mono<Void> disconnect(HttpServerRequest request) {
        request.withConnection(
                connection -> {
                    connection.channel().config().setOption(ChannelOption.SO_LINGER, 0);
                    connection.dispose();
                });
        return Mono.empty();
    }

    private HttpResponse<String> post(String path, String key, String body) throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .header("X-Managed-Agents-Internal-Token", "must-be-stripped")
                        .POST(HttpRequest.BodyPublishers.ofString(body));
        if (key != null) request.header("Idempotency-Key", key);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertFailure(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(response.body())
                .contains("\"code\":\"upstream_unavailable\"", "same Idempotency-Key");
        assertThat(response.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(response.headers().firstValue("X-Request-ID")).isPresent();
    }
}
