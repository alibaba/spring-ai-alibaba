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
package io.ma.managed.server.agentservice.execution.remote;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.store.ObjectStore;
import io.ma.managed.server.durable.ManagedProfile;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Private agentrt.v1 transport. No end-user or worker credential crosses the boundary. */
public final class RuntimeClient {
    private static final ThreadLocal<String> TRACE = new ThreadLocal<>();

    /** Scope the HTTP parent to the synchronous submission on the blocking worker. */
    public static <T> T traced(String value, Supplier<T> submit) {
        if (value == null || !value.matches("00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]"))
            return submit.get();
        String previous = TRACE.get();
        TRACE.set(value);
        try {
            return submit.get();
        } finally {
            if (previous == null) TRACE.remove();
            else TRACE.set(previous);
        }
    }

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final URI address;
    private final SecretKeySpec secret;

    public RuntimeClient(URI address, String key) {
        if (!List.of("http", "https").contains(address.getScheme())
                || address.getHost() == null
                || address.getUserInfo() != null
                || address.getQuery() != null
                || address.getFragment() != null)
            throw new IllegalArgumentException("Invalid Durable Runtime URL");
        this.address = address;
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32)
            throw new IllegalArgumentException("Runtime signing key must have at least 32 bytes");
        this.secret = new SecretKeySpec(bytes, "HmacSHA256");
    }

    private String sign(ManagedProfile profile, String operation, byte[] body) {
        var claims =
                DurableJson.value(
                        Map.of(
                                "tenant",
                                profile.tenant(),
                                "subject",
                                "ma:"
                                        + DurableJson.hash(
                                                List.of(profile.namespace(), profile.owner())),
                                "sessionId",
                                profile.session().key().sessionId(),
                                "operation",
                                operation,
                                "digest",
                                ObjectStore.digest(body),
                                "exp",
                                System.currentTimeMillis() + 30000));
        var codec = Base64.getUrlEncoder().withoutPadding();
        String input =
                "platform.v1."
                        + codec.encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8));
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(secret);
            return input
                    + "."
                    + codec.encodeToString(mac.doFinal(input.getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    public JsonNode call(ManagedProfile profile, String op, Object arguments) {
        var data = (ObjectNode) DurableJson.value(arguments).deepCopy();
        data.put("sessionId", profile.session().key().sessionId());
        var envelope = DurableJson.value(Map.of("version", "agentrt.v1", "data", data));
        byte[] bytes = envelope.toString().getBytes(StandardCharsets.UTF_8);
        var builder = HttpRequest.newBuilder(address.resolve("/v1/session/" + op));
        if (TRACE.get() != null) builder.header("traceparent", TRACE.get());
        var request =
                builder.timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "Bearer " + sign(profile, op, bytes))
                        .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                        .build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                if (response.statusCode() != 200) {
                    if (response.statusCode() == 403)
                        throw new SecurityException("Runtime access denied");
                    var code =
                            switch (response.statusCode()) {
                                case 404 -> DurableException.Code.NOT_FOUND;
                                case 409 -> DurableException.Code.CONFLICT;
                                case 410 -> DurableException.Code.CURSOR_EXPIRED;
                                case 400, 413, 422 -> DurableException.Code.INVALID;
                                default -> DurableException.Code.UNAVAILABLE;
                            };
                    throw new DurableException(
                            code, "Runtime " + op + " returned " + response.statusCode());
                }
                var responseBytes = body.readNBytes(16 * 1024 * 1024 + 1);
                if (responseBytes.length > 16 * 1024 * 1024)
                    throw new IOException("Response too large");
                var result = DurableJson.parse(new String(responseBytes, StandardCharsets.UTF_8));
                if (!"agentrt.v1".equals(result.path("version").asText())
                        || !result.path("data").isObject())
                    throw new IOException("Unexpected protocol response");
                return result.required("data");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Runtime request interrupted", e);
        } catch (IOException e) {
            throw new DurableException(DurableException.Code.UNAVAILABLE, "Runtime unavailable", e);
        }
    }
}
