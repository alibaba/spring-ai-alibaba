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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.durable.DurableJson;
import io.agentscope.extensions.durable.mcp.McpConnections;
import io.agentscope.extensions.durable.mcp.McpExecutor;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedProfile;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class ManagedDefinitionsTest {
    private ManagedDefinitions definitions() {
        return new ManagedDefinitions(
                DurableJson.parse(
                        """
                        {"model":{"provider":"openai","api":"openai-completions","id":"model","credentialEnv":"MANAGED_MODEL_KEY"}}
                        """),
                mock(ManagedMcpClients.class));
    }

    private ObjectNode resolved() {
        return (ObjectNode)
                DurableJson.parse(
                        """
                        {"agentSnapshot":{"name":"agent","model":"model"},"session":{"ownerId":"owner"},"environment":{"id":"environment","type":"local"}}
                        """);
    }

    @Test
    void managedPiFreezesModelRoutesAndRefusesIncompatiblePublications() {
        var definitions =
                new ManagedDefinitions(
                        DurableJson.parse(
                                """
                                {
                                  "model":{"provider":"openai","api":"openai-completions","id":"a","credentialEnv":"MANAGED_MODEL_KEY"},
                                  "other":{"provider":"openai","api":"openai-completions","id":"b","credentialEnv":"MANAGED_MODEL_OTHER"},
                                  "legacy":{"provider":"openai","api":"openai-responses","id":"a","credentialEnv":"MANAGED_MODEL_KEY"}
                                }
                                """),
                        mock(ManagedMcpClients.class));
        var input = resolved();
        var spec =
                input.withObject("/agentSnapshot")
                        .put("harness", "pi")
                        .put("harnessVersion", "1.10.0");
        var first = definitions.freeze("tenant", "namespace", "id", input);
        spec.put("model", "other");
        var second = definitions.freeze("tenant", "namespace", "id2", input);
        assertEquals("a", first.model().path("id").asText());
        assertNotEquals(
                RuntimeDefinition.route(first.model()), RuntimeDefinition.route(second.model()));
        assertNotEquals(first.binding().definitionVersion(), second.binding().definitionVersion());
        spec.put("model", "legacy");
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions.freeze("tenant", "namespace", "id3", input));
        spec.put("model", "model").put("harnessVersion", "next");
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions.freeze("tenant", "namespace", "id4", input));
        spec.put("harness", "codex").remove("harnessVersion");
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions.freeze("tenant", "namespace", "id5", input));
    }

    @Test
    void blankModelUsesOnlyTheConfiguredDefaultAlias() {
        var input = resolved();
        input.withObject("/agentSnapshot").put("model", "");
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions().freeze("tenant", "namespace", "id", input));
        var definitions =
                new ManagedDefinitions(
                        DurableJson.parse(
                                """
                                {"default":{"provider":"openai","api":"openai-completions","id":"fixture","credentialEnv":"MANAGED_MODEL_KEY"}}
                                """),
                        mock(ManagedMcpClients.class));
        assertEquals(
                "fixture",
                definitions.freeze("tenant", "namespace", "id", input).model().path("id").asText());
    }

    @Test
    void admittedSandboxBindingsIncludeTheExecutorTargetKind() {
        var profile = definitions().freeze("tenant", "namespace", "id", resolved());
        Map.of("execute", "sandbox.exec", "read_file", "fs.download", "write_file", "fs.upload")
                .forEach(
                        (name, operation) ->
                                assertEquals(
                                        DurableJson.value(
                                                Map.of("kind", "sandbox", "operation", operation)),
                                        profile.binding(name, "hands").target()));
    }

    @Test
    void discoveryFreezesRecoveryDescriptorsAndHidesControlTools() {
        var client = mock(McpClientWrapper.class);
        var tool =
                DurableJson.convert(
                        DurableJson.parse(
                                """
                                {"name":"work","description":"work","inputSchema":{"type":"object"},
                                 "_meta":{"io.agentscope.durable/execution":{"version":1,"queryTool":"query","cancelTool":"cancel","idempotentStart":false}}}
                                """),
                        McpSchema.Tool.class);
        var query =
                DurableJson.convert(
                        DurableJson.parse(
                                """
                                {"name":"query","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true}}
                                """),
                        McpSchema.Tool.class);
        var cancel =
                DurableJson.convert(
                        DurableJson.parse(
                                """
                                {"name":"cancel","inputSchema":{"type":"object"}}
                                """),
                        McpSchema.Tool.class);
        when(client.listTools()).thenReturn(Mono.just(List.of(tool, query, cancel)));
        try (var pool = new McpConnections(2, Duration.ofMinutes(1), config -> client);
                var clients = new ManagedMcpClients(pool)) {
            var definitions =
                    new ManagedDefinitions(
                            DurableJson.parse(
                                    """
                                    {"model":{"provider":"openai","api":"openai-completions","id":"model","credentialEnv":"MANAGED_MODEL_KEY"}}
                                    """),
                            clients);
            var input = resolved();
            input.withObject("/agentSnapshot")
                    .set(
                            "mcpServers",
                            DurableJson.value(
                                    List.of(
                                            Map.of(
                                                    "name",
                                                    "remote",
                                                    "url",
                                                    "https://fixture.example/mcp"))));
            input.withObject("/agentSnapshot")
                    .set(
                            "tools",
                            DurableJson.parse(
                                    """
                                    [{"type":"mcp_toolset","mcpServerName":"remote","defaultConfig":{"enabled":true,"permissionPolicy":{"type":"always_allow"}}}]
                                    """));
            var profile = definitions.freeze("tenant", "namespace", "id", input);
            assertFalse(profile.tools().containsKey("remote__query"));
            assertFalse(profile.tools().containsKey("remote__cancel"));
            var frozen = profile.tools().get("remote__work");
            assertNotNull(frozen);
            assertEquals(ManagedProfile.Permission.ALLOW, frozen.permission());
            assertEquals(DurableJson.value(tool), frozen.target().get("descriptor"));
            assertEquals(
                    DurableJson.value(query), frozen.target().path("recoveryTools").get("query"));
            assertEquals(0, pool.status().borrowed());
            var executor =
                    new McpExecutor(
                            profile.binding("remote__work", "platform"),
                            invocation -> {
                                throw new AssertionError("No execution during discovery");
                            },
                            Duration.ofSeconds(1));
            assertEquals(true, executor.capabilities().lookupByExecutionId());
            assertEquals(true, executor.capabilities().cancellation());
        }
    }

    @Test
    void resourcesAndMemoryTargetsAreFrozenAndCannotEscapeTheWorkspace() {
        var input = resolved();
        input.set(
                "memoryMounts",
                DurableJson.value(List.of(Map.of("storeId", "notes", "name", "Notes"))));
        input.withObject("/session")
                .set(
                        "resources",
                        DurableJson.value(
                                List.of(
                                        Map.of(
                                                "type",
                                                "file",
                                                "filename",
                                                "brief.txt",
                                                "content",
                                                "frozen"))));
        var frozen = definitions().freeze("tenant", "namespace", "id", input);
        assertEquals(
                "frozen",
                frozen.resolved().path("definitionFiles").path("resources/brief.txt").asText());
        assertEquals(ManagedProfile.Kind.MEMORY, frozen.tool("memory").kind());
        assertEquals(
                "notes",
                frozen.tool("memory").target().path("mounts").get(0).path("storeId").asText());
        input.withObject("/session")
                .set(
                        "resources",
                        DurableJson.value(
                                List.of(
                                        Map.of(
                                                "type",
                                                "file",
                                                "filename",
                                                "../escape",
                                                "content",
                                                "bad"))));
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions().freeze("tenant", "namespace", "id", input));
    }

    @Test
    void unsupportedWiringIsRejectedBeforeAProfileCanBeAdmitted() {
        var input = resolved();
        input.withObject("/agentSnapshot").set("jev", DurableJson.value(Map.of("enabled", true)));
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions().freeze("tenant", "namespace", "id", input));
        input.withObject("/agentSnapshot").remove("jev");
        input.withObject("/environment").put("type", "self_hosted");
        assertThrows(
                IllegalArgumentException.class,
                () -> definitions().freeze("tenant", "namespace", "id", input));
    }
}
