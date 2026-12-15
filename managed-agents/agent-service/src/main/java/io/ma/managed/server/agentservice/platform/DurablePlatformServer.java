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
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.ExecutionRequest;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.ExecutionThreads;
import io.ma.managed.server.agentservice.execution.TurnAdmissions;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.durable.ManagedProfileStore;
import io.ma.managed.server.durable.ManagedRuntimeClient;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.function.Function;

/** Internal callbacks for the independently deployed Tool Worker. */
public final class DurablePlatformServer implements AutoCloseable {
    private ManagedTeamWork team;

    DurablePlatformServer withTeam(ManagedTeamWork team) {
        this.team = team;
        return this;
    }

    private final HttpServer server;
    private final ExecutorService threads;
    private final String handsToken;
    private final ManagedProfileStore profiles;
    private final TurnAdmissions admissions;
    private final ManagedControlPlane control;
    private final Function<SessionKey, JsonNode> freshPolicy;

    public DurablePlatformServer(
            InetSocketAddress address,
            ManagedProfileStore profiles,
            TurnAdmissions admissions,
            ManagedControlPlane control,
            Function<SessionKey, JsonNode> freshPolicy,
            String handsToken,
            int parallelism)
            throws IOException {
        this.handsToken = DurableJson.text(handsToken, "hands token");
        if (parallelism < 0)
            throw new IllegalArgumentException("HTTP parallelism cannot be negative");
        this.profiles = profiles;
        this.admissions = admissions;
        this.control = control;
        this.freshPolicy = freshPolicy;
        server = HttpServer.create(address, 128);
        threads = ExecutionThreads.create(parallelism, "managed-service-platform");
        server.setExecutor(threads);
        server.createContext("/internal/durable/platform", this::platform);
    }

    private boolean matches(HttpExchange exchange, String expected) {
        String supplied = exchange.getRequestHeaders().getFirst(ManagedRuntimeClient.TOKEN);
        return supplied != null
                && MessageDigest.isEqual(
                        supplied.getBytes(StandardCharsets.UTF_8),
                        expected.getBytes(StandardCharsets.UTF_8));
    }

    private void platform(HttpExchange exchange) throws IOException {
        try (exchange) {
            try {
                if (!matches(exchange, handsToken))
                    throw new SecurityException("Hands role required");
                if (!"POST".equals(exchange.getRequestMethod())) {
                    reply(exchange, 405, Map.of("error", "method"));
                    return;
                }
                byte[] bytes = exchange.getRequestBody().readNBytes(1024 * 1024 + 1);
                if (bytes.length > 1024 * 1024) {
                    reply(exchange, 413, Map.of("error", "limit"));
                    return;
                }
                var request = DurableJson.parse(new String(bytes, StandardCharsets.UTF_8));
                if (!"1".equals(request.path("version").asText()))
                    throw new IllegalArgumentException("Version required");
                var payload = request.required("payload");
                var session = DurableJson.convert(payload.required("session"), SessionKey.class);
                Object result =
                        switch (request.required("operation").asText()) {
                            case "profile" -> profiles.get(session);
                            case "sandbox-settled" -> {
                                yield Map.of("settled", admissions.sandboxSettled(session));
                            }
                            case "mcp" -> {
                                // Credential lookup is restricted to frozen mounts. The Hands
                                // execution boundary authorizes top-level requests; its durable
                                // batch manifest authorizes leaf requests with independent IDs.
                                var profile = profiles.get(session);
                                var tool = profile.tool(payload.required("tool").asText());
                                if (tool.kind() != ManagedProfile.Kind.MCP)
                                    throw new SecurityException("MCP tool required");
                                var ids = profile.resolved().path("session").path("vaultIds");
                                var credentials =
                                        ids.isArray() && !ids.isEmpty()
                                                ? control.credentials(profile.owner(), ids)
                                                : DurableJson.value(List.of());
                                yield ManagedMcpClients.credentials(
                                        tool.target().required("server"), credentials);
                            }
                            case "team-issue" -> {
                                if (team == null)
                                    throw new SecurityException("Hands role required");
                                var execution =
                                        DurableJson.convert(
                                                payload.required("request"),
                                                ExecutionRequest.class);
                                if (!session.equals(execution.session()))
                                    throw new SecurityException("Execution scope differs");
                                String action = payload.required("action").asText();
                                admissions.authorizeExecution(execution);
                                if ("start".equals(action))
                                    admissions.authorizeStart(execution, freshPolicy::apply);
                                yield team.issue(execution, action);
                            }
                            case "device" -> {
                                var execution =
                                        DurableJson.convert(
                                                payload.required("request"),
                                                ExecutionRequest.class);
                                if (!session.equals(execution.session()))
                                    throw new SecurityException("Execution scope differs");
                                var profile = profiles.get(session);
                                var tool = profile.tool(execution.call().name());
                                if (tool.kind() != ManagedProfile.Kind.DEVICE)
                                    throw new SecurityException("Device tool required");
                                String action = payload.required("action").asText();
                                if ("start".equals(action))
                                    admissions.authorizeStart(execution, freshPolicy::apply);
                                else admissions.authorizeExecution(execution);
                                yield control.device(
                                        profile.owner(),
                                        DurableJson.value(
                                                Map.of(
                                                        "deviceId",
                                                                tool.target()
                                                                        .required("deviceId")
                                                                        .asText(),
                                                        "sessionId", session.sessionId(),
                                                        "turnId", execution.turnId(),
                                                        "executionId", execution.executionId(),
                                                        "action", action,
                                                        "path",
                                                                execution
                                                                        .call()
                                                                        .arguments()
                                                                        .path("path")
                                                                        .asText(""))));
                            }
                            case "execution", "execution-start" -> {
                                var execution =
                                        DurableJson.convert(
                                                payload.required("request"),
                                                ExecutionRequest.class);
                                if (!session.equals(execution.session()))
                                    throw new SecurityException("Execution scope differs");
                                if ("execution-start".equals(request.path("operation").asText()))
                                    admissions.authorizeStart(execution, freshPolicy::apply);
                                else admissions.authorizeExecution(execution);
                                yield Map.of("authorized", true);
                            }
                            default ->
                                    throw new IllegalArgumentException(
                                            "Unknown platform operation");
                        };
                reply(exchange, 200, Map.of("version", "1", "result", result));
            } catch (SecurityException error) {
                reply(exchange, 403, Map.of("error", "forbidden"));
            } catch (IllegalArgumentException error) {
                reply(exchange, 400, Map.of("error", "invalid"));
            } catch (RuntimeException error) {
                reply(exchange, 503, Map.of("error", "unavailable"));
            }
        }
    }

    private static void reply(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = DurableJson.value(body).toString().getBytes(StandardCharsets.UTF_8);
        write(exchange, status, bytes);
    }

    private static void write(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    public int port() {
        return server.getAddress().getPort();
    }

    public void start() {
        server.start();
    }

    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}
