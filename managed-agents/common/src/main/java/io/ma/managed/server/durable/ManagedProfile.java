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
import io.agentscope.durable.DurableTypes.SessionSpec;
import io.agentscope.durable.DurableTypes.ThreadBinding;
import io.agentscope.durable.ToolBinding;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Platform-owned, immutable admission. Durable owns every execution fact and recovery decision. */
public record ManagedProfile(
        SessionSpec session,
        String tenant,
        String namespace,
        String owner,
        JsonNode resolved,
        JsonNode model,
        Map<String, Tool> tools) {
    public static final String HARNESS = "managed-agents-java";

    public boolean collaborative() {
        return resolved.path("collaborative").asBoolean();
    }

    public enum Kind {
        ISSUE,
        REVIEW,
        DEVICE,
        SANDBOX,
        MCP,
        CHILD,
        MEMORY,
        BATCH
    }

    public enum Permission {
        ALLOW,
        ASK,
        DENY
    }

    /** Targets are admitted configuration, never executable target overrides from model arguments. */
    public record Tool(Kind kind, JsonNode schema, JsonNode target, Permission permission) {
        public Tool {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(permission);
            schema = DurableJson.copy(schema);
            target = DurableJson.copy(target);
            if (!schema.isObject() || !target.isObject())
                throw new IllegalArgumentException("Tool schema and target must be objects");
        }

        public String route() {
            return switch (kind) {
                case CHILD, MEMORY, REVIEW -> "platform";
                default -> "hands";
            };
        }

        public ToolBinding binding(String version, String route) {
            return new ToolBinding(
                    schema.required("name").asText(), version, route, schema, target);
        }
    }

    /** One frozen catalog supplies both Brain schemas and Hands target verification. */
    public List<ToolBinding> bindings() {
        return tools.values().stream()
                .map(tool -> tool.binding(binding().definitionVersion(), tool.route()))
                .toList();
    }

    public ToolBinding binding(String name, String route) {
        return tool(name).binding(binding().definitionVersion(), route);
    }

    public ManagedProfile {
        Objects.requireNonNull(session);
        DurableJson.text(tenant, "tenant");
        DurableJson.text(namespace, "namespace");
        DurableJson.text(owner, "owner");
        resolved = DurableJson.copy(resolved);
        model = DurableJson.copy(model);
        tools = Map.copyOf(tools);
        ManagedModelBinding.validate(model);
        if (!HARNESS.equals(session.primaryBinding().harness())
                || !session.key().equals(key(tenant, namespace, session.key().sessionId())))
            throw new IllegalArgumentException("Managed Session identity mismatch");
        if (!resolved.isObject() || !model.isObject())
            throw new IllegalArgumentException("Frozen Agent and model configuration required");
        if (!session.primaryBinding().definitionVersion().equals(version(resolved, model, tools)))
            throw new IllegalArgumentException("Managed definition digest mismatch");
        tools.forEach(
                (name, tool) -> {
                    if (!name.equals(tool.schema().path("name").asText()))
                        throw new IllegalArgumentException("Tool schema name mismatch");
                });
    }

    public ThreadBinding binding() {
        return session.primaryBinding();
    }

    public static SessionSpec specification(SessionKey key, String version, String stateVersion) {
        return new SessionSpec(key, new ThreadBinding(HARNESS, version, stateVersion), null);
    }

    public static SessionKey key(String tenant, String namespace, String id) {
        return new SessionKey("managed:" + DurableJson.hash(List.of(tenant, namespace)), id);
    }

    public static String version(JsonNode resolved, JsonNode model, Map<String, Tool> tools) {
        var normalized = new LinkedHashMap<String, Object>();
        tools.forEach(
                (name, tool) ->
                        normalized.put(
                                name,
                                tool.kind() == Kind.CHILD
                                        ? Map.of(
                                                "kind",
                                                tool.kind(),
                                                "schema",
                                                tool.schema(),
                                                "permission",
                                                tool.permission(),
                                                "target",
                                                Map.of(
                                                        "definitionVersion",
                                                        tool.target()
                                                                .path("session")
                                                                .path("primaryBinding")
                                                                .path("definitionVersion")
                                                                .asText(),
                                                        "owner",
                                                        tool.target().path("owner").asText()))
                                        : tool));
        return DurableJson.hash(List.of(definition(resolved), model, normalized));
    }

    private static JsonNode definition(JsonNode resolved) {
        var result = (ObjectNode) resolved.deepCopy();
        result.remove("session");
        if (result.path("childAgents").isObject()) {
            var children = (ObjectNode) result.get("childAgents");
            children.fields()
                    .forEachRemaining(
                            entry -> children.set(entry.getKey(), definition(entry.getValue())));
        }
        return result;
    }

    public Tool tool(String name) {
        var value = tools.get(name);
        if (value == null || value.permission() == Permission.DENY)
            throw new SecurityException("Tool is not admitted for this Session");
        return value;
    }
}
