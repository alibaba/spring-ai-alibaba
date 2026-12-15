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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.durable.DurableJson;
import io.agentscope.extensions.durable.mcp.McpConnections;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ManagedMcpClientsTest {
    @Test
    void connectsWithTheSdkTransportWithoutChangingTheFrozenCatalog() {
        try (var pool =
                        new McpConnections(
                                4,
                                Duration.ofMinutes(1),
                                config -> {
                                    assertEquals(
                                            "streamable_http", config.path("transport").asText());
                                    return mock(McpClientWrapper.class);
                                });
                var clients = new ManagedMcpClients(pool)) {
            var session = ManagedProfile.key("tenant", "namespace", "session");
            var server =
                    DurableJson.value(
                            Map.of(
                                    "name",
                                    "probe",
                                    "transport",
                                    "http",
                                    "url",
                                    "https://example.com/mcp"));
            try (var lease = clients.borrow(session, server)) {
                assertEquals("http", server.path("transport").asText());
            }
        }
    }

    @Test
    void leasesAreSessionScopedAndCredentialRotationReleasesTheOldConnection() {
        try (var pool =
                        new McpConnections(
                                4, Duration.ofMinutes(1), config -> mock(McpClientWrapper.class));
                var clients = new ManagedMcpClients(pool)) {
            var first = ManagedProfile.key("tenant", "namespace", "one");
            var second = ManagedProfile.key("tenant", "namespace", "two");
            var config =
                    DurableJson.parse(
                            "{\"name\":\"remote\",\"headers\":{\"Authorization\":\"old\"}}");
            try (var original = clients.borrow(first, config);
                    var shared = clients.borrow(first, config);
                    var isolated = clients.borrow(second, config);
                    var rotated =
                            clients.borrow(
                                    first,
                                    DurableJson.parse(config.toString().replace("old", "new")))) {
                assertSame(original.client(), shared.client());
                assertNotSame(original.client(), isolated.client());
                assertNotSame(original.client(), rotated.client());
                assertEquals(1, pool.status().retiring());
            }
            assertEquals(0, pool.status().retiring());
            assertEquals(0, pool.status().borrowed());
        }
    }

    @Test
    void credentialRotationKeepsEndpointAndOriginalMountFrozen() {
        var server =
                DurableJson.parse(
                        """
                        {"name":"tools","url":"https://tools.example/mcp",
                         "headers":{"X-Api-Key":"${API_KEY}"},"queryParams":{"project":"${PROJECT}"}}
                        """);
        var credentials =
                DurableJson.value(
                        List.of(
                                Map.of(
                                        "type",
                                        "environment_variable",
                                        "target",
                                        "API_KEY",
                                        "secret",
                                        "$value\\with-slash"),
                                Map.of(
                                        "type",
                                        "environment_variable",
                                        "target",
                                        "PROJECT",
                                        "secret",
                                        "tenant"),
                                Map.of(
                                        "type",
                                        "mcp_oauth",
                                        "target",
                                        "tools",
                                        "secret",
                                        DurableJson.value(Map.of("access_token", "rotated"))
                                                .toString()),
                                Map.of(
                                        "type",
                                        "static_bearer",
                                        "target",
                                        "https://other.example/mcp",
                                        "secret",
                                        "not-for-tools")));
        var resolved = ManagedMcpClients.credentials(server, credentials);
        assertEquals("Bearer rotated", resolved.at("/headers/Authorization").asText());
        assertEquals("$value\\with-slash", resolved.at("/headers/X-Api-Key").asText());
        assertEquals("tenant", resolved.at("/queryParams/project").asText());
        assertEquals(server.get("url"), resolved.get("url"));
        assertEquals("${API_KEY}", server.at("/headers/X-Api-Key").asText());
        assertFalse(server.path("headers").has("Authorization"));
    }

    @Test
    void rejectsUnresolvedOrConflictingCredentials() {
        var server =
                DurableJson.parse(
                        """
                        {"name":"tools","url":"https://tools.example/mcp","headers":{"Authorization":"Bearer fixed"}}
                        """);
        var bearer =
                DurableJson.parse(
                        """
                        [{"type":"static_bearer","target":"tools","secret":"second"}]
                        """);
        assertThrows(
                IllegalArgumentException.class,
                () -> ManagedMcpClients.credentials(server, bearer));
        var unresolved =
                DurableJson.parse(
                        """
                        {"name":"tools","url":"https://tools.example/mcp","headers":{"X-Key":"${MISSING}"}}
                        """);
        assertThrows(
                IllegalArgumentException.class,
                () -> ManagedMcpClients.credentials(unresolved, DurableJson.parse("[]")));
    }

    @Test
    void timeoutUsesAdmittedConfiguration() {
        assertEquals(
                Duration.ofMinutes(5),
                ManagedMcpClients.timeout(DurableJson.parse("{\"timeout\":\"PT5M\"}")));
        assertThrows(
                IllegalArgumentException.class,
                () -> ManagedMcpClients.timeout(DurableJson.parse("{\"timeout\":\"PT0S\"}")));
    }
}
