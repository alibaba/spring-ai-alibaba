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
package io.ma.managed.server.durable;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.durable.DurableException;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** Internal Tool Worker client for authorized platform callbacks. */
public final class ManagedRuntimeClient {
    public static final String TOKEN = "X-Managed-Agents-Runtime-Token";
    private final URI base;
    private final String token;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public ManagedRuntimeClient(URI base, String token) {
        this.base = URI.create(base.toString().replaceAll("/+$", "") + "/");
        this.token = DurableJson.text(token, "runtime token");
        if (!Objects.equals(base.getScheme(), "http") && !Objects.equals(base.getScheme(), "https"))
            throw new IllegalArgumentException("Runtime endpoint must be HTTP(S)");
    }

    public ManagedProfile profile(SessionKey session) {
        try (var timing = ManagedStageTiming.start("hands.profile", session.sessionId())) {
            return DurableJson.convert(
                    call("profile", Map.of("session", session)), ManagedProfile.class);
        }
    }

    public JsonNode call(String operation, Object payload) {
        var request =
                HttpRequest.newBuilder(base.resolve("platform"))
                        .timeout(Duration.ofSeconds(60))
                        .header(TOKEN, token)
                        .header("Content-Type", "application/json")
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        DurableJson.value(
                                                        Map.of(
                                                                "version",
                                                                "1",
                                                                "operation",
                                                                operation,
                                                                "payload",
                                                                payload))
                                                .toString()))
                        .build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            byte[] bytes;
            try (var body = response.body()) {
                bytes = body.readNBytes(16 * 1024 * 1024 + 1);
            }
            if (bytes.length > 16 * 1024 * 1024)
                throw new IllegalStateException("Platform response exceeds limit");
            if (response.statusCode() == 403 || response.statusCode() == 401)
                throw new SecurityException("Platform runtime authorization denied");
            if (response.statusCode() != 200)
                throw new DurableException(
                        DurableException.Code.UNAVAILABLE, "Platform operation unavailable");
            var result = DurableJson.parse(new String(bytes, StandardCharsets.UTF_8));
            if (!"1".equals(result.path("version").asText()))
                throw new DurableException(
                        DurableException.Code.INCOMPATIBLE, "Platform response version differs");
            return result.required("result");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Platform request interrupted");
        } catch (IOException error) {
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Platform request unconfirmed");
        }
    }
}
