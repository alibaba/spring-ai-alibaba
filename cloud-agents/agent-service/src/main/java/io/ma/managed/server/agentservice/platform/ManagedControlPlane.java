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
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.server.ResponseStatusException;

/** Resource admission and policy refresh remain Control Plane responsibilities. */
public final class ManagedControlPlane {
    public static final String TOKEN = "X-Managed-Agents-Internal-Token";
    private final PlatformDirectory directory;
    private final URI base;
    private final String token;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public ManagedControlPlane(URI base, String token) {
        this(base, token, null);
    }

    ManagedControlPlane(URI base, String token, PlatformDirectory directory) {
        this.directory = directory;
        this.base = base;
        this.token = DurableJson.text(token, "control token");
    }

    JsonNode resolveRevision(JsonNode input, HttpHeaders headers) {
        var builder =
                request("/api/internal/agent-revisions/resolve")
                        .POST(HttpRequest.BodyPublishers.ofString(input.toString()));
        for (String name :
                List.of(
                        "Authorization",
                        "X-API-Key",
                        "X-Managed-Agents-Tenant",
                        "X-Managed-Agents-Namespace")) {
            String value = headers.getFirst(name);
            if (value != null) builder.header(name, value);
        }
        return call(builder.build());
    }

    JsonNode published(JsonNode release, boolean collaborative, boolean teamwork) {
        var requestBody =
                DurableJson.value(
                        Map.of(
                                "owner",
                                release.required("owner"),
                                "agent",
                                release.required("agent"),
                                "version",
                                release.required("version"),
                                "collaborative",
                                collaborative,
                                "teamwork",
                                teamwork));
        return call(
                request("/api/internal/agent-revisions/published")
                        .POST(HttpRequest.BodyPublishers.ofString(requestBody.toString()))
                        .build());
    }

    JsonNode heads(long after) {
        return call(request("/api/internal/agent-revisions/heads?after=" + after).GET().build());
    }

    JsonNode revisionPolicy(String scope) {
        if (!scope.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("Invalid resource scope");
        return call(request("/api/internal/agent-revisions/policies/" + scope).GET().build());
    }

    public JsonNode projection(String id, String tenant) {
        return projection(id, tenant, true);
    }

    public JsonNode policy(String id, String tenant) {
        return projection(id, tenant, false).required("policy");
    }

    private JsonNode projection(String id, String tenant, boolean configuration) {
        return call(
                request(
                                "/api/internal/runtime-sessions/"
                                        + URLEncoder.encode(id, StandardCharsets.UTF_8)
                                        + "/projection?configuration="
                                        + configuration
                                        + "&tenant="
                                        + URLEncoder.encode(tenant, StandardCharsets.UTF_8))
                        .GET()
                        .build());
    }

    public JsonNode credentials(String owner, JsonNode vaultIds) {
        return call(request("/api/internal/vaults/resolve")
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        DurableJson.value(
                                                        Map.of(
                                                                "ownerId",
                                                                owner,
                                                                "vaultIds",
                                                                vaultIds))
                                                .toString()))
                        .build())
                .required("credentials");
    }

    JsonNode account(String field, String value, String bearer) {
        if (directory != null && "userId".equals(field)) {
            var known = directory.account(value, bearer);
            if (known != null) return known;
        }
        var builder = request("/api/internal/session-account");
        if (bearer != null) builder.header("Authorization", bearer);
        try {
            var account =
                    call(
                            builder.POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    DurableJson.value(Map.of(field, value))
                                                            .toString()))
                                    .build());
            if (directory != null) directory.remember(account, bearer);
            return account;
        } catch (ResponseStatusException e) {
            if (e.getStatusCode().value() == 403)
                throw new SecurityException("Account unavailable");
            throw e;
        }
    }

    JsonNode release(String owner, String agent) {
        return directory == null ? null : directory.release(owner, agent);
    }

    JsonNode issue(String root, JsonNode input) {
        return call(
                request("/api/internal/runtime-sessions/" + root + "/team-issue")
                        .POST(HttpRequest.BodyPublishers.ofString(input.toString()))
                        .build());
    }

    String verifyExecutionDevice(String owner, String digest) {
        return call(request("/api/internal/verify-execution-device")
                        .header("X-Managed-Agents-Internal-User", owner)
                        .POST(
                                HttpRequest.BodyPublishers.ofString(
                                        DurableJson.value(Map.of("digest", digest)).toString()))
                        .build())
                .required("deviceId")
                .asText();
    }

    public JsonNode device(String owner, JsonNode input) {
        return call(
                request("/api/internal/durable-device")
                        .header("X-Managed-Agents-Internal-User", owner)
                        .POST(HttpRequest.BodyPublishers.ofString(input.toString()))
                        .build());
    }

    public JsonNode memory(String owner, String environment, JsonNode input) {
        return call(
                request("/api/internal/durable-memory")
                        .header("X-Managed-Agents-Internal-User", owner)
                        .header("X-Managed-Agents-Internal-Environment", environment)
                        .POST(HttpRequest.BodyPublishers.ofString(input.toString()))
                        .build());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(base.resolve(path))
                .timeout(Duration.ofSeconds(30))
                .header(TOKEN, token)
                .header("Content-Type", "application/json");
    }

    private JsonNode call(HttpRequest request) {
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var body = response.body()) {
                if (response.statusCode() >= 500
                        || response.statusCode() == 429
                        || response.statusCode() == 408)
                    throw new DurableException(
                            DurableException.Code.UNAVAILABLE,
                            "Control Plane temporarily unavailable");
                if (response.statusCode() < 200 || response.statusCode() >= 300)
                    throw new ResponseStatusException(
                            HttpStatusCode.valueOf(response.statusCode()),
                            "Control Plane rejected resource request");
                var bytes = body.readNBytes(16 * 1024 * 1024 + 1);
                if (bytes.length > 16 * 1024 * 1024)
                    throw new IllegalStateException("Resource projection too large");
                return DurableJson.parse(new String(bytes, StandardCharsets.UTF_8));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Control Plane request interrupted", e);
        } catch (java.io.IOException e) {
            throw new DurableException(
                    DurableException.Code.UNAVAILABLE, "Control Plane unavailable", e);
        }
    }
}
