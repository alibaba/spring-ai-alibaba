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
package io.ma.managed.server.agentservice.platform;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.ma.managed.server.agentservice.execution.remote.RuntimeClient;
import io.ma.managed.server.durable.ManagedStageTiming;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Thin transport. All store and provider calls run off Reactor's event loops. */
@RestController
public final class ManagedSessionController {
    private record ReadKey(
            String sessionId, String identity, String cursor, String preview, boolean messages) {}

    private final Map<ReadKey, Mono<JsonNode>> reads = new ConcurrentHashMap<>();
    private final ManagedSessions sessions;

    public ManagedSessionController(ManagedSessions sessions) {
        this.sessions = sessions;
    }

    @PostMapping(value = "/v1/sessions/inbox", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> inbox(@RequestBody String json, @RequestHeader HttpHeaders headers) {
        return Mono.fromCallable(
                        () ->
                                DurableJson.value(sessions.inbox(headers, DurableJson.parse(json)))
                                        .toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping(value = "/v1/sessions", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> create(@RequestBody String json, @RequestHeader HttpHeaders headers) {
        return Mono.fromCallable(
                        () ->
                                DurableJson.value(
                                                sessions.create(
                                                        DurableJson.parse(json),
                                                        headers,
                                                        requestId(headers)))
                                        .toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping(value = "/v1/sessions", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> list(
            @RequestHeader HttpHeaders headers,
            @RequestParam(required = false) String after,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(defaultValue = "false") boolean summary) {
        return Mono.fromCallable(
                        () ->
                                DurableJson.value(sessions.list(headers, after, limit, summary))
                                        .toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping(value = "/v1/sessions/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> get(
            @PathVariable String id,
            @RequestHeader HttpHeaders headers,
            @RequestParam(required = false) Integer windowSize) {
        return Mono.fromCallable(
                        () ->
                                DurableJson.value(
                                                windowSize == null
                                                        ? sessions.authorizedView(id, headers)
                                                        : sessions.authorizedView(
                                                                id, headers, windowSize))
                                        .toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping(value = "/v1/sessions/{id}/device", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> device(
            @PathVariable String id, @RequestBody String json, @RequestHeader HttpHeaders headers) {
        return Mono.fromCallable(
                        () ->
                                DurableJson.value(
                                                sessions.device(
                                                        id, headers, DurableJson.parse(json)))
                                        .toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping(value = "/v1/sessions/{id}/requests", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> request(
            @PathVariable String id, @RequestBody String json, @RequestHeader HttpHeaders headers) {
        String identity = ManagedStageTiming.requestIdentity(headers.getFirst("Idempotency-Key"));
        var queue = ManagedStageTiming.start("service.queue", identity);
        return Mono.fromCallable(
                        () -> {
                            if (queue != null) queue.close();
                            var body = DurableJson.parse(json);
                            return DurableJson.value(
                                            RuntimeClient.traced(
                                                    headers.getFirst("traceparent"),
                                                    () ->
                                                            sessions.request(
                                                                    id,
                                                                    headers,
                                                                    body.required("operation")
                                                                            .asText(),
                                                                    body.path("payload"),
                                                                    requestId(headers))))
                                    .toString();
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping(value = "/v1/sessions/{id}/events", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> events(
            @PathVariable String id,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "100") int limit,
            @RequestHeader HttpHeaders headers) {
        return Mono.fromCallable(
                        () -> {
                            var key = sessions.authorize(id, headers, "read");
                            return DurableJson.value(
                                            sessions.request(
                                                    key,
                                                    sessions.actor(key, headers),
                                                    "events",
                                                    DurableJson.value(page(cursor, limit)),
                                                    "read"))
                                    .toString();
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping(
            value = "/v1/sessions/{id}/events/stream",
            produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(
            @PathVariable String id,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) String deltas,
            @RequestHeader HttpHeaders headers) {
        String resume = headers.getFirst("Last-Event-ID");
        String position = resume == null || resume.isEmpty() ? cursor : resume;
        String identity = DurableJson.hash(headers);
        boolean messages =
                deltas != null
                        && Arrays.stream(deltas.split(","))
                                .anyMatch(name -> "MESSAGE".equalsIgnoreCase(name.trim()));
        return Flux.defer(
                () -> {
                    var next = new AtomicReference<>(position);
                    var live = new AtomicReference<String>();
                    var opened = new AtomicBoolean();
                    var delay = new AtomicLong();
                    var lastWrite = new AtomicLong(System.nanoTime());
                    return Mono.defer(
                                    () ->
                                            read(
                                                    new ReadKey(
                                                            id,
                                                            identity,
                                                            next.get(),
                                                            live.get(),
                                                            messages),
                                                    headers))
                            .flatMapMany(
                                    batch -> {
                                        boolean empty =
                                                batch.required("events").isEmpty()
                                                        && batch.path("previews").isEmpty();
                                        boolean more = batch.path("hasMore").asBoolean();
                                        delay.set(
                                                more
                                                        ? 0
                                                        : empty
                                                                ? Math.min(
                                                                        messages ? 400 : 2000,
                                                                        Math.max(
                                                                                100,
                                                                                delay.get() * 2))
                                                                : 50);
                                        next.set(batch.required("cursor").asText());
                                        live.set(batch.path("previewPosition").asText(null));
                                        if (empty
                                                && System.nanoTime() - lastWrite.get()
                                                        > Duration.ofSeconds(10).toNanos()) {
                                            opened.set(true);
                                            lastWrite.set(System.nanoTime());
                                            return Flux.just(
                                                    ServerSentEvent.<String>builder()
                                                            .comment("heartbeat")
                                                            .build());
                                        }
                                        if (!empty) {
                                            opened.set(true);
                                            lastWrite.set(System.nanoTime());
                                        }
                                        var provisional =
                                                Flux.fromIterable(batch.path("previews"))
                                                        .map(
                                                                item ->
                                                                        ServerSentEvent
                                                                                .<String>builder()
                                                                                .event(
                                                                                        "message.delta")
                                                                                .data(
                                                                                        item
                                                                                                .toString())
                                                                                .build());
                                        var committed =
                                                Flux.fromIterable(batch.required("events"))
                                                        .map(
                                                                item ->
                                                                        ServerSentEvent
                                                                                .<String>builder()
                                                                                .event(
                                                                                        item.required(
                                                                                                        "type")
                                                                                                .asText())
                                                                                .id(
                                                                                        item.required(
                                                                                                        "cursor")
                                                                                                .asText())
                                                                                .data(
                                                                                        item
                                                                                                .toString())
                                                                                .build());
                                        return Flux.concat(provisional, committed);
                                    })
                            .repeatWhen(
                                    done ->
                                            done.concatMap(
                                                    n -> Mono.delay(Duration.ofMillis(delay.get())),
                                                    1))
                            .onErrorResume(
                                    DurableException.class,
                                    error -> {
                                        if (opened.get()
                                                && error.code()
                                                        == DurableException.Code.CURSOR_EXPIRED)
                                            return Flux.just(
                                                    ServerSentEvent.<String>builder()
                                                            .event("resync")
                                                            .data("{}")
                                                            .build());
                                        return Flux.error(error);
                                    })
                            .onErrorResume(
                                    SecurityException.class,
                                    denied -> opened.get() ? Flux.empty() : Flux.error(denied));
                });
    }

    // Share only simultaneous reads with identical request credentials and
    // positions. Each client drains its page independently before polling again.
    private Mono<JsonNode> read(ReadKey key, HttpHeaders headers) {
        return reads.computeIfAbsent(
                key,
                k ->
                        Mono.delay(Duration.ofMillis(5))
                                .then(
                                        Mono.fromCallable(
                                                        () -> {
                                                            var data = page(k.cursor(), 100);
                                                            if (k.messages()) {
                                                                data.put("preview", true);
                                                                data.put(
                                                                        "previewPosition",
                                                                        k.preview());
                                                            }
                                                            return DurableJson.value(
                                                                    sessions.request(
                                                                            k.sessionId(),
                                                                            headers,
                                                                            "events",
                                                                            DurableJson.value(data),
                                                                            "read"));
                                                        })
                                                .subscribeOn(Schedulers.boundedElastic()))
                                .doOnTerminate(() -> reads.remove(k))
                                .cache());
    }

    private static Map<String, Object> page(String cursor, int limit) {
        var page = new LinkedHashMap<String, Object>();
        page.put("cursor", cursor);
        page.put("limit", limit);
        return page;
    }

    private static String requestId(HttpHeaders headers) {
        String id = headers.getFirst("Idempotency-Key");
        if (id == null || id.isBlank()) id = UUID.randomUUID().toString();
        if (id.length() > 256) throw new IllegalArgumentException("Idempotency-Key too long");
        return id;
    }
}
