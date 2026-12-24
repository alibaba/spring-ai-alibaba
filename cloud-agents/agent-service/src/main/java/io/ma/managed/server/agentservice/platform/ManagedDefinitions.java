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
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.codec.agentscope.AgentScopeCheckpointCodec;
import io.agentscope.extensions.durable.mcp.McpExecutor;
import io.agentscope.extensions.durable.mcp.McpRecovery;
import io.ma.managed.server.durable.ManagedMcpClients;
import io.ma.managed.server.durable.ManagedModelBinding;
import io.ma.managed.server.durable.ManagedProfile;
import io.ma.managed.server.web.catalog.spec.AgentSpecCodec;
import io.ma.managed.server.web.catalog.spec.EffectiveAgentDefinition;
import io.ma.managed.server.web.managed.AgentVersionSnapshot;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Converts admitted control-plane resources into one immutable Java Harness definition. */
public final class ManagedDefinitions {
    private final JsonNode models;
    private final ManagedMcpClients mcp;

    public ManagedDefinitions(JsonNode models, ManagedMcpClients mcp) {
        if (!models.isObject() || models.isEmpty())
            throw new IllegalArgumentException("Managed model catalog required");
        models.elements().forEachRemaining(ManagedModelBinding::validate);
        this.models = models.deepCopy();
        this.mcp = mcp;
    }

    @SuppressWarnings("unchecked")
    public ManagedProfile freeze(String tenant, String namespace, String id, JsonNode resolved) {
        return freeze(tenant, namespace, id, resolved, 0);
    }

    @SuppressWarnings("unchecked")
    private ManagedProfile freeze(
            String tenant, String namespace, String id, JsonNode resolved, int depth) {
        if (depth > 8) throw new IllegalArgumentException("Child definition depth exceeds eight");
        var frozen = (ObjectNode) resolved.deepCopy();
        freezeFiles(frozen);
        var raw = frozen.required("agentSnapshot");
        RemoteSessions.validatePublication(raw);
        var effective =
                EffectiveAgentDefinition.resolve(
                        DurableJson.convert(raw, Map.class),
                        frozen.path("session").path("agentOverridesJson").asText(null));
        frozen.set("agentSnapshot", DurableJson.value(effective));
        RemoteSessions.validatePublication(frozen.required("agentSnapshot"));
        var spec =
                DurableJson.convert(frozen.required("agentSnapshot"), AgentVersionSnapshot.class);
        if (frozen.path("agentSnapshot").hasNonNull("jev"))
            throw new IllegalArgumentException("JEV middleware is not a Durable execution binding");
        if (spec.skillRepositories() != null && !spec.skillRepositories().isEmpty())
            throw new IllegalArgumentException(
                    "Skills must be frozen into definitionFiles before admission");
        if (spec.multiagent() != null
                && spec.multiagent().agents() != null
                && !spec.multiagent().agents().isEmpty())
            throw new IllegalArgumentException(
                    "Child Agents must be frozen into childAgents before admission");
        String environmentType = frozen.path("environment").path("type").asText();
        if (!environmentType.isEmpty() && !List.of("cloud", "local").contains(environmentType))
            throw new IllegalArgumentException(
                    "Managed Durable supports cloud and local environments");
        var model =
                models.get(
                        spec.model() == null || spec.model().isBlank() ? "default" : spec.model());
        if (model == null)
            throw new IllegalArgumentException("Agent model alias is not configured");
        if (!"openai-completions".equals(model.path("api").asText()))
            throw new IllegalArgumentException("Managed Pi requires openai-completions");
        var tools = new LinkedHashMap<String, ManagedProfile.Tool>();
        var settings = AgentSpecCodec.managedToolsConfig(spec.tools(), spec.mcpServers());
        var policies = AgentSpecCodec.toPermissionPolicyMap(spec.tools());
        String fallback = AgentSpecCodec.defaultAgentPermissionPolicy(spec.tools());
        for (var definition :
                List.of(
                        sandbox(
                                "execute",
                                "sandbox.exec",
                                "Execute a command in the managed sandbox.",
                                Map.of(
                                        "command",
                                        Map.of("type", "string"),
                                        "timeout_seconds",
                                        Map.of("type", "integer", "minimum", 1, "maximum", 600)),
                                List.of("command")),
                        sandbox(
                                "read_file",
                                "fs.download",
                                "Read a sandbox file as base64.",
                                Map.of("path", Map.of("type", "string")),
                                List.of("path")),
                        sandbox(
                                "write_file",
                                "fs.upload",
                                "Write base64 content to a sandbox file.",
                                Map.of(
                                        "path",
                                        Map.of("type", "string"),
                                        "content",
                                        Map.of("type", "string")),
                                List.of("path", "content")))) {
            String name = definition.schema().path("name").asText();
            boolean denied =
                    settings.getDeny() != null
                            && (settings.getDeny().contains(name)
                                    || settings.getDeny().contains("*"));
            boolean allowed =
                    settings.getAllow() != null && settings.getAllow().contains(name)
                            || settings.isDefaultToolsEnabled() && !settings.isStrictAllow();
            if (!denied && allowed && frozen.hasNonNull("environment"))
                tools.put(
                        name,
                        new ManagedProfile.Tool(
                                definition.kind(),
                                definition.schema(),
                                definition.target(),
                                permission(policies.getOrDefault(name, fallback))));
        }
        if (spec.mcpServers() != null)
            for (var serverSpec : spec.mcpServers()) {
                var server = DurableJson.value(serverSpec);
                try (var connection =
                        mcp.borrow(
                                ManagedProfile.key(tenant, namespace, id),
                                ManagedMcpClients.credentials(
                                        server, frozen.path("vaultCredentials")))) {
                    var catalog = connection.client().listTools().block(Duration.ofSeconds(30));
                    var controls = new HashSet<String>();
                    for (var remote : catalog) {
                        var recovery = McpRecovery.advertised(DurableJson.value(remote));
                        if (recovery == null) continue;
                        controls.add(recovery.queryTool());
                        if (recovery.cancelTool() != null) controls.add(recovery.cancelTool());
                    }
                    for (var remote : catalog) {
                        if (controls.contains(remote.name())) continue;
                        String name = serverSpec.name() + "__" + remote.name();
                        if (serverSpec.disableTools() != null
                                && serverSpec.disableTools().contains(remote.name())) continue;
                        if (serverSpec.enableTools() != null
                                && !serverSpec.enableTools().isEmpty()
                                && !serverSpec.enableTools().contains(remote.name())) continue;
                        var binding =
                                McpExecutor.binding(
                                        name, "discovery", "platform", server, remote, catalog);
                        tools.put(
                                name,
                                new ManagedProfile.Tool(
                                        ManagedProfile.Kind.MCP,
                                        binding.schema(),
                                        binding.target(),
                                        permission(
                                                policies.getOrDefault(
                                                        name,
                                                        policies.getOrDefault(
                                                                serverSpec.name() + "__*",
                                                                "always_ask")))));
                    }
                }
            }
        if (frozen.path("collaborative").asBoolean()
                || depth > 0
                        && frozen.path("toolNames").isArray()
                        && DurableJson.convert(frozen.path("toolNames"), List.class)
                                .contains("request_review")) {
            var schema =
                    DurableJson.value(
                            Map.of(
                                    "name",
                                    "request_review",
                                    "description",
                                    "Request a human decision on a proposal before proceeding.",
                                    "parameters",
                                    Map.of(
                                            "type",
                                            "object",
                                            "properties",
                                            Map.of("proposal", Map.of("type", "string")),
                                            "required",
                                            List.of("proposal"),
                                            "additionalProperties",
                                            false)));
            tools.put(
                    "request_review",
                    new ManagedProfile.Tool(
                            ManagedProfile.Kind.REVIEW,
                            schema,
                            DurableJson.value(Map.of()),
                            ManagedProfile.Permission.ASK));
        }
        if (depth == 1
                && frozen.path("teamwork").asBoolean()
                && frozen.path("collaborative").asBoolean()) {
            String name = "team_create_issue";
            tools.put(
                    name,
                    new ManagedProfile.Tool(
                            ManagedProfile.Kind.ISSUE,
                            DurableJson.value(
                                    Map.of(
                                            "name",
                                            name,
                                            "description",
                                            "Propose one work item for the owner. Approval is"
                                                    + " required before creation.",
                                            "parameters",
                                            Map.of(
                                                    "type",
                                                    "object",
                                                    "properties",
                                                    Map.of(
                                                            "title",
                                                            Map.of(
                                                                    "type",
                                                                    "string",
                                                                    "maxLength",
                                                                    240),
                                                            "description",
                                                            Map.of(
                                                                    "type",
                                                                    "string",
                                                                    "maxLength",
                                                                    4096)),
                                                    "required",
                                                    List.of("title", "description"),
                                                    "additionalProperties",
                                                    false))),
                            DurableJson.value(Map.of()),
                            ManagedProfile.Permission.ASK));
        }
        if (depth == 0 && frozen.hasNonNull("personalDeviceId")) {
            var schema =
                    DurableJson.value(
                            Map.of(
                                    "name",
                                    "device_read_file",
                                    "description",
                                    "Read one UTF-8 .txt or .md file (up to 64 KiB) in the"
                                            + " user's paired folder, with their approval. Use"
                                            + " a relative path.",
                                    "parameters",
                                    Map.of(
                                            "type",
                                            "object",
                                            "properties",
                                            Map.of(
                                                    "path",
                                                    Map.of("type", "string", "maxLength", 512)),
                                            "required",
                                            List.of("path"),
                                            "additionalProperties",
                                            false)));
            tools.put(
                    "device_read_file",
                    new ManagedProfile.Tool(
                            ManagedProfile.Kind.DEVICE,
                            schema,
                            DurableJson.value(
                                    Map.of(
                                            "deviceId",
                                            frozen.required("personalDeviceId").asText())),
                            ManagedProfile.Permission.ASK));
        }
        if (frozen.path("memoryMounts").isArray() && !frozen.path("memoryMounts").isEmpty()) {
            var schema =
                    DurableJson.value(
                            Map.of(
                                    "name",
                                    "memory",
                                    "description",
                                    "Read and update admitted shared memories. Stores: "
                                            + frozen.path("memoryMounts")
                                            + ". Use get/search before put/delete;"
                                            + " expectedVersion=0 creates a new document.",
                                    "parameters",
                                    Map.of(
                                            "type",
                                            "object",
                                            "properties",
                                            Map.of(
                                                    "storeId", Map.of("type", "string"),
                                                    "operation",
                                                            Map.of(
                                                                    "enum",
                                                                    List.of(
                                                                            "get", "search", "put",
                                                                            "delete")),
                                                    "path", Map.of("type", "string"),
                                                    "content", Map.of("type", "string"),
                                                    "expectedVersion",
                                                            Map.of("type", "integer", "minimum", 0),
                                                    "after", Map.of("type", "string")),
                                            "required",
                                            List.of("storeId", "operation"),
                                            "additionalProperties",
                                            false)));
            tools.put(
                    "memory",
                    new ManagedProfile.Tool(
                            ManagedProfile.Kind.MEMORY,
                            schema,
                            DurableJson.value(Map.of("mounts", frozen.path("memoryMounts"))),
                            permission(policies.getOrDefault("memory", fallback))));
        }
        if (tools.values().stream()
                .anyMatch(
                        tool ->
                                tool.permission() == ManagedProfile.Permission.ALLOW
                                        && List.of(
                                                        ManagedProfile.Kind.MCP,
                                                        ManagedProfile.Kind.SANDBOX)
                                                .contains(tool.kind()))) {
            var call =
                    Map.of(
                            "type",
                            "object",
                            "properties",
                            Map.of(
                                    "name",
                                    Map.of("type", "string"),
                                    "arguments",
                                    Map.of("type", "object")),
                            "required",
                            List.of("name", "arguments"),
                            "additionalProperties",
                            false);
            var schema =
                    DurableJson.value(
                            Map.of(
                                    "name",
                                    "tool_batch",
                                    "description",
                                    "Execute an ordered batch of tools with allow permission.",
                                    "parameters",
                                    Map.of(
                                            "type",
                                            "object",
                                            "properties",
                                            Map.of(
                                                    "calls",
                                                    Map.of(
                                                            "type",
                                                            "array",
                                                            "minItems",
                                                            1,
                                                            "maxItems",
                                                            128,
                                                            "items",
                                                            call)),
                                            "required",
                                            List.of("calls"))));
            tools.put(
                    "tool_batch",
                    new ManagedProfile.Tool(
                            ManagedProfile.Kind.BATCH,
                            schema,
                            DurableJson.value(Map.of()),
                            ManagedProfile.Permission.ALLOW));
        }
        // Explicitly frozen child profiles are supplied by trusted resource admission, never model
        // arguments.
        frozen.path("childAgents")
                .fields()
                .forEachRemaining(
                        entry -> {
                            String name = "agent__" + entry.getKey();
                            var schema =
                                    DurableJson.value(
                                            Map.of(
                                                    "name",
                                                    name,
                                                    "description",
                                                    "Delegate and wait for this specialist. "
                                                            + entry.getValue()
                                                                    .path("agentSnapshot")
                                                                    .path("description")
                                                                    .asText(),
                                                    "parameters",
                                                    Map.of(
                                                            "type",
                                                            "object",
                                                            "properties",
                                                            Map.of(
                                                                    "input",
                                                                    Map.of("type", "string")),
                                                            "required",
                                                            List.of("input"))));
                            tools.put(
                                    name,
                                    new ManagedProfile.Tool(
                                            ManagedProfile.Kind.CHILD,
                                            schema,
                                            DurableJson.value(
                                                    freeze(
                                                            tenant,
                                                            namespace,
                                                            "template-" + entry.getKey(),
                                                            entry.getValue(),
                                                            depth + 1)),
                                            ManagedProfile.Permission.ALLOW));
                        });
        if (frozen.path("childAgents").size() > 0 && !frozen.path("teamwork").asBoolean()) {
            var workers = new ArrayList<String>();
            frozen.path("childAgents").fieldNames().forEachRemaining(workers::add);
            var schema =
                    DurableJson.value(
                            Map.of(
                                    "name",
                                    "start_job",
                                    "description",
                                    "Start an independent background specialist. Return to"
                                            + " the user without waiting. Completion will"
                                            + " arrive in this session.",
                                    "parameters",
                                    Map.of(
                                            "type",
                                            "object",
                                            "properties",
                                            Map.of(
                                                    "agent",
                                                    Map.of("type", "string", "enum", workers),
                                                    "input",
                                                    Map.of("type", "string")),
                                            "required",
                                            List.of("agent", "input"),
                                            "additionalProperties",
                                            false)));
            if (tools.putIfAbsent(
                            "start_job",
                            new ManagedProfile.Tool(
                                    ManagedProfile.Kind.CHILD,
                                    schema,
                                    DurableJson.value(Map.of("detached", true)),
                                    ManagedProfile.Permission.ALLOW))
                    != null) throw new IllegalArgumentException("Reserved tool name start_job");
            jobTool(
                    tools,
                    "list_jobs",
                    "List up to 32 recent background jobs in this conversation.",
                    Map.of(),
                    List.of(),
                    ManagedProfile.Permission.ALLOW);
            jobTool(
                    tools,
                    "get_job",
                    "Read a background specialist's current status and evidence.",
                    Map.of("taskId", Map.of("type", "string")),
                    List.of("taskId"),
                    ManagedProfile.Permission.ALLOW);
            jobTool(
                    tools,
                    "update_job",
                    "Send new guidance to an active background job after user confirmation.",
                    Map.of("taskId", Map.of("type", "string"), "input", Map.of("type", "string")),
                    List.of("taskId", "input"),
                    ManagedProfile.Permission.ASK);
        }
        if (frozen.has("toolNames")) {
            if (!frozen.path("toolNames").isArray())
                throw new IllegalArgumentException("Child tool names must be an array");
            var allowed = new HashSet<String>();
            for (var name : frozen.path("toolNames")) {
                if (!name.isTextual() || !tools.containsKey(name.asText()))
                    throw new IllegalArgumentException("Child requested an unavailable tool");
                allowed.add(name.asText());
            }
            tools.keySet().removeIf(name -> !allowed.contains(name));
        }
        var key = ManagedProfile.key(tenant, namespace, id);
        return new ManagedProfile(
                ManagedProfile.specification(
                        key,
                        ManagedProfile.version(frozen, model, tools),
                        AgentScopeCheckpointCodec.STATE_VERSION),
                tenant,
                namespace,
                frozen.required("session").required("ownerId").asText(),
                frozen,
                model,
                tools);
    }

    private static void jobTool(
            Map<String, ManagedProfile.Tool> tools,
            String name,
            String description,
            Map<String, Object> properties,
            List<String> required,
            ManagedProfile.Permission permission) {
        var schema =
                DurableJson.value(
                        Map.of(
                                "name",
                                name,
                                "description",
                                description,
                                "parameters",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        properties,
                                        "required",
                                        required,
                                        "additionalProperties",
                                        false)));
        if (tools.putIfAbsent(
                        name,
                        new ManagedProfile.Tool(
                                ManagedProfile.Kind.CHILD,
                                schema,
                                DurableJson.value(Map.of("job", true)),
                                permission))
                != null) throw new IllegalArgumentException("Reserved job tool name " + name);
    }

    private static void freezeFiles(ObjectNode frozen) {
        var resources = frozen.path("session").path("resources");
        if (resources.isMissingNode() || resources.isNull()) return;
        if (!resources.isArray())
            throw new IllegalArgumentException("Session resources must be an array");
        var files = frozen.withObject("/definitionFiles");
        for (var resource : resources) {
            if (!"file".equals(resource.path("type").asText())
                    || !resource.path("content").isTextual())
                throw new IllegalArgumentException(
                        "Session file resources require admitted text content");
            String name = resource.path("filename").asText();
            if (name.isBlank() || name.contains("/") || name.contains("\\") || name.contains(".."))
                throw new IllegalArgumentException(
                        "Resource filename must be a single path component");
            String key = "resources/" + name;
            if (files.has(key) && !files.get(key).equals(resource.get("content")))
                throw new IllegalArgumentException(
                        "Resource filename conflicts with a frozen definition");
            files.set(key, resource.get("content"));
        }
    }

    private static ManagedProfile.Tool sandbox(
            String name,
            String operation,
            String description,
            Map<String, Object> properties,
            List<String> required) {
        var schema =
                DurableJson.value(
                        Map.of(
                                "name",
                                name,
                                "description",
                                description,
                                "parameters",
                                Map.of(
                                        "type",
                                        "object",
                                        "properties",
                                        properties,
                                        "required",
                                        required,
                                        "additionalProperties",
                                        false)));
        return new ManagedProfile.Tool(
                ManagedProfile.Kind.SANDBOX,
                schema,
                DurableJson.value(Map.of("kind", "sandbox", "operation", operation)),
                ManagedProfile.Permission.ALLOW);
    }

    private static ManagedProfile.Permission permission(String value) {
        return switch (value) {
            case "deny" -> ManagedProfile.Permission.DENY;
            case "always_ask" -> ManagedProfile.Permission.ASK;
            default -> ManagedProfile.Permission.ALLOW;
        };
    }
}
