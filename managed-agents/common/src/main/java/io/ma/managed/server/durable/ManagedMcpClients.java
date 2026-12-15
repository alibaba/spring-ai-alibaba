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
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.extensions.durable.mcp.McpConnections;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Platform credential resolution and tenant/session scoping; Durable owns connection lifecycle. */
public final class ManagedMcpClients implements AutoCloseable {
    private final McpConnections connections;

    public ManagedMcpClients() {
        this(new McpConnections());
    }

    public ManagedMcpClients(McpConnections connections) {
        this.connections = connections;
    }

    public McpConnections.Lease borrow(SessionKey session, JsonNode server) {
        String identity = DurableJson.hash(List.of(session, server.required("name").asText()));
        // The console stores "http". Normalize only the connection, preserving the frozen binding.
        var config = (ObjectNode) server.deepCopy();
        String transport = server.path("transport").asText("").toLowerCase(Locale.ROOT);
        config.put(
                "transport",
                switch (transport) {
                    case "", "http", "streamable-http", "streamablehttp", "streamable_http" ->
                            "streamable_http";
                    case "sse" -> "sse";
                    default ->
                            throw new IllegalArgumentException("Unsupported Managed MCP transport");
                });
        return connections.borrow(identity, config);
    }

    /** Resolve only explicitly targeted Vault credentials. Endpoint and tool identity stay frozen. */
    public static JsonNode credentials(JsonNode server, JsonNode credentials) {
        var result = (ObjectNode) server.deepCopy();
        var variables = new HashMap<String, String>();
        String authorization = null;
        for (var credential : credentials) {
            String type = credential.path("type").asText();
            String target = credential.path("target").asText();
            String secret = credential.path("secret").asText();
            if ("environment_variable".equals(type)) {
                if (variables.putIfAbsent(target, secret) != null)
                    throw new IllegalArgumentException("Duplicate Vault variable target");
            } else if (!target.isBlank()
                    && (target.equals(server.path("name").asText())
                            || target.equals(server.path("url").asText()))) {
                String token =
                        switch (type) {
                            case "static_bearer" -> secret;
                            case "mcp_oauth", "oauth_token" ->
                                    DurableJson.parse(secret).required("access_token").asText();
                            default -> null;
                        };
                if (token != null) {
                    if (authorization != null || token.isBlank())
                        throw new IllegalArgumentException("Ambiguous or empty MCP credential");
                    authorization = "Bearer " + token;
                }
            }
        }
        var placeholder = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");
        for (String field : List.of("headers", "queryParams")) {
            if (!result.path(field).isObject()) continue;
            var values = (ObjectNode) result.get(field);
            values.fields()
                    .forEachRemaining(
                            entry -> {
                                var matcher = placeholder.matcher(entry.getValue().asText());
                                var expanded = new StringBuilder();
                                while (matcher.find()) {
                                    String value = variables.get(matcher.group(1));
                                    if (value == null)
                                        throw new IllegalArgumentException(
                                                "Unresolved Vault placeholder");
                                    matcher.appendReplacement(
                                            expanded, Matcher.quoteReplacement(value));
                                }
                                matcher.appendTail(expanded);
                                values.put(entry.getKey(), expanded.toString());
                            });
        }
        if (authorization != null) {
            var headers = result.withObject("/headers");
            var names = headers.fieldNames();
            while (names.hasNext())
                if ("authorization".equalsIgnoreCase(names.next()))
                    throw new IllegalArgumentException(
                            "MCP credential conflicts with an explicit authorization header");
            headers.put("Authorization", authorization);
        }
        return result;
    }

    public static Duration timeout(JsonNode server) {
        return duration(server, "timeout", Duration.ofSeconds(60));
    }

    private static Duration duration(JsonNode server, String field, Duration fallback) {
        String value = server.path(field).asText("");
        Duration duration = value.isBlank() ? fallback : Duration.parse(value);
        if (duration.isZero() || duration.isNegative())
            throw new IllegalArgumentException("MCP timeout must be positive");
        return duration;
    }

    public void close() {
        connections.close();
    }
}
