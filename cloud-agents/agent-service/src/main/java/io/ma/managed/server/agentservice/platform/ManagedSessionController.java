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

import io.agentscope.durable.DurableJson;
import io.ma.managed.server.durable.ManagedStageTiming;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private static final int STREAM_BUFFER_CAPACITY = 256;
    private static final Duration STREAM_POLICY_RECHECK = Duration.ofSeconds(15);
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
            @RequestParam(defaultValue = "100") int limit) {
        return Mono.fromCallable(
                        () -> DurableJson.value(sessions.list(headers, after, limit)).toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @GetMapping(value = "/v1/sessions/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> get(@PathVariable String id, @RequestHeader HttpHeaders headers) {
        return Mono.fromCallable(
                        () -> DurableJson.value(sessions.authorizedView(id, headers)).toString())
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
                                            sessions.request(
                                                    id,
                                                    headers,
                                                    body.required("operation").asText(),
                                                    body.path("payload"),
                                                    requestId(headers)))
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
        String position = cursor == null ? headers.getFirst("Last-Event-ID") : cursor;
        boolean messages =
                deltas != null
                        && Arrays.stream(deltas.split(","))
                                .anyMatch(name -> "MESSAGE".equalsIgnoreCase(name.trim()));
        return Flux.defer(
                () -> {
                    var next = new AtomicReference<>(position);
                    var live = new AtomicReference<String>();
                    var opened = new AtomicBoolean();
                    return Mono.fromCallable(
                                    () -> {
                                        var data = page(next.get(), 100);
                                        if (messages) {
                                            data.put("preview", true);
                                            data.put("previewPosition", live.get());
                                        }
                                        return DurableJson.value(
                                                sessions.request(
                                                        id,
                                                        headers,
                                                        "events",
                                                        DurableJson.value(data),
                                                        "read"));
                                    })
                            .subscribeOn(Schedulers.boundedElastic())
                            .flatMapMany(
                                    batch -> {
                                        opened.set(true);
                                        next.set(batch.required("cursor").asText());
                                        live.set(batch.path("previewPosition").asText(null));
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
                            .repeatWhen(done -> done.delayElements(Duration.ofMillis(400)))
                            .onErrorResume(
                                    SecurityException.class,
                                    denied -> opened.get() ? Flux.empty() : Flux.error(denied));
                });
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
