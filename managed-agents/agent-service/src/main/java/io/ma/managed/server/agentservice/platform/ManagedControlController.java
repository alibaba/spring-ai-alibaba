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
import io.agentscope.durable.DurableJson;
import io.ma.managed.server.durable.ManagedProfile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Trusted Control Plane transport retains the original caller and its finite authorization context. */
@RestController
public final class ManagedControlController {
    private final ManagedSessions sessions;
    private final String token;

    public ManagedControlController(
            ManagedSessions sessions, @Value("${managed-agents.internal-token}") String token) {
        this.sessions = sessions;
        this.token = DurableJson.text(token, "internal token");
    }

    private JsonNode authenticated(String header, String body) {
        if (header == null
                || !MessageDigest.isEqual(
                        header.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8)))
            throw new SecurityException("Control Plane required");
        var request = DurableJson.parse(body);
        var context = request.required("context");
        if (context.path("version").asInt() != 1
                || context.path("permissionExpiresAt").asLong() <= System.currentTimeMillis())
            throw new SecurityException("Caller authorization expired");
        return request;
    }

    @PostMapping(
            value = "/internal/platform/revisions/notify",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> notifyRelease(
            @RequestHeader(name = ManagedControlPlane.TOKEN, required = false) String secret,
            @RequestBody String body) {
        return Mono.fromCallable(
                        () -> {
                            sessions.revisions.notifyRelease(
                                    authenticated(secret, body).required("changes"));
                            return "{}";
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping(
            value = "/internal/platform/sessions/binding",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> binding(
            @RequestHeader(name = ManagedControlPlane.TOKEN, required = false) String secret,
            @RequestBody String body) {
        return Mono.fromCallable(() -> sessions.binding(authenticated(secret, body)).toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping(
            value = "/internal/platform/sessions/provision",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> provision(
            @RequestHeader(name = ManagedControlPlane.TOKEN, required = false) String token,
            @RequestBody String body) {
        return Mono.fromCallable(
                        () -> {
                            var request = authenticated(token, body);
                            var context = request.required("context");
                            return DurableJson.value(
                                            sessions.provision(
                                                    context.required("tenant").asText(),
                                                    context.required("namespace").asText(),
                                                    context.required("sessionId").asText(),
                                                    request.required("configuration"),
                                                    request.required("policy"),
                                                    context.required("actor"),
                                                    request.path("view")))
                                    .toString();
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping(
            value = "/internal/platform/sessions/channel",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> channel(
            @RequestHeader(name = ManagedControlPlane.TOKEN, required = false) String secret,
            @RequestBody String body) {
        return Mono.fromCallable(
                        () ->
                                DurableJson.value(
                                                sessions.directMessage(authenticated(secret, body)))
                                        .toString())
                .subscribeOn(Schedulers.boundedElastic());
    }

    @PostMapping(
            value = "/internal/platform/sessions/request",
            produces = MediaType.APPLICATION_JSON_VALUE)
    public Mono<String> request(
            @RequestHeader(name = ManagedControlPlane.TOKEN, required = false) String token,
            @RequestBody String body) {
        return Mono.fromCallable(
                        () -> {
                            var request = authenticated(token, body);
                            var context = request.required("context");
                            var key =
                                    ManagedProfile.key(
                                            context.required("tenant").asText(),
                                            context.required("namespace").asText(),
                                            context.required("sessionId").asText());
                            return DurableJson.value(
                                            sessions.request(
                                                    key,
                                                    context.required("actor"),
                                                    request.required("operation").asText(),
                                                    request.path("payload"),
                                                    context.required("commandId").asText()))
                                    .toString();
                        })
                .subscribeOn(Schedulers.boundedElastic());
    }
}
