/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.alibaba.cloud.ai.sandbox.spi;

import com.alibaba.cloud.ai.sandbox.tools.mcp.SaaMCPTool;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Backend-neutral MCP tool discovery for sandbox sessions.
 *
 * <p>MCP servers are registered inside the sandbox through
 * {@link SandboxSession#addMcpServers(Map, boolean)}; this helper enumerates the tools they
 * expose and wraps each in a {@link SaaMCPTool}. Filtering by whitelist and blacklist
 * matches the previous runtime converter behaviour.
 *
 * <p>Discovery results are normalized from either a flat map
 * ({@code {toolName: metadata}}) or a server-name envelope
 * ({@code {serverName: {toolName: metadata}}}). Metadata follows the AgentScope Runtime
 * shape {@code {"json_schema":{"function":{"description":...,"parameters":<JSON Schema>}}}}
 * with {@code inputSchema}, {@code input_schema}, and root-level schemas accepted as
 * fallbacks. The extracted parameter schema becomes the tool's top-level
 * {@code inputSchema}.
 */
public final class McpSandboxTools {

	private static final ObjectMapper MAPPER = new ObjectMapper();

	private static final List<String> SCHEMA_KEYS = List.of("inputSchema", "input_schema", "parameters");

	private McpSandboxTools() {
	}

	/**
	 * Create MCP tool callbacks for all tools exposed by the configured servers.
	 * @param session sandbox session
	 * @param serverConfigs MCP server configuration containing an {@code mcpServers} entry
	 * @param whitelist optional allowed tool names; empty means all
	 * @param blacklist optional denied tool names
	 * @return tool callbacks bound to the session
	 */
	public static List<SaaMCPTool> create(SandboxSession session, Map<String, Object> serverConfigs,
			Set<String> whitelist, Set<String> blacklist) {
		if (serverConfigs == null || !serverConfigs.containsKey("mcpServers")) {
			throw new IllegalArgumentException("MCP server configuration must contain 'mcpServers'");
		}
		Object rawServers = serverConfigs.get("mcpServers");
		if (!(rawServers instanceof Map<?, ?>)) {
			throw new IllegalArgumentException("MCP server configuration 'mcpServers' must be a map");
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> servers = (Map<String, Object>) rawServers;
		if (servers.isEmpty()) {
			return List.of();
		}
		Set<String> allowed = whitelist == null ? Set.of() : whitelist;
		Set<String> denied = blacklist == null ? Set.of() : blacklist;
		session.addMcpServers(serverConfigs, false);

		List<SaaMCPTool> tools = new ArrayList<>();
		for (String serverName : servers.keySet()) {
			Map<String, Object> serverTools = toolsForServer(session.listTools(serverName), serverName);
			for (Map.Entry<String, Object> entry : serverTools.entrySet()) {
				String toolName = entry.getKey();
				if (!allowed.isEmpty() && !allowed.contains(toolName)) {
					continue;
				}
				if (denied.contains(toolName)) {
					continue;
				}
				Map<String, Object> info = asMap(entry.getValue());
				Map<String, Object> function = asMap(asMap(info.get("json_schema")).get("function"));
				String description = extractDescription(info, function);
				Map<String, Object> schema = extractParameterSchema(info, function);
				SaaMCPTool tool = new SaaMCPTool(
						new SandboxToolSchema(toolName, toolName, description, toJson(schema)));
				tool.setSession(session);
				tools.add(tool);
			}
		}
		return tools;
	}

	/** Register MCP servers and return only whitelisted tools. */
	public static List<SaaMCPTool> create(SandboxSession session, Map<String, Object> serverConfigs,
			Set<String> whitelist) {
		return create(session, serverConfigs, whitelist, Set.of());
	}

	/** Register MCP servers and return all exposed tools. */
	public static List<SaaMCPTool> create(SandboxSession session, Map<String, Object> serverConfigs) {
		return create(session, serverConfigs, Set.of(), Set.of());
	}

	private static String extractDescription(Map<String, Object> info, Map<String, Object> function) {
		Object description = function.get("description");
		if (!(description instanceof String text) || text.isBlank()) {
			description = info.get("description");
		}
		return description instanceof String text ? text : "";
	}

	private static Map<String, Object> extractParameterSchema(Map<String, Object> info,
			Map<String, Object> function) {
		Map<String, Object> parameters = asMap(function.get("parameters"));
		if (!parameters.isEmpty()) {
			return parameters;
		}
		Map<String, Object> jsonSchema = asMap(info.get("json_schema"));
		Map<String, Object> nestedSchema = schemaField(jsonSchema);
		if (nestedSchema != null && looksLikeJsonSchema(nestedSchema)) {
			return nestedSchema;
		}
		if (looksLikeJsonSchema(jsonSchema)) {
			return jsonSchema;
		}
		Map<String, Object> schemaField = schemaField(info);
		if (schemaField != null && !schemaField.isEmpty()) {
			return schemaField;
		}
		if (looksLikeJsonSchema(function)) {
			return function;
		}
		if (looksLikeJsonSchema(info)) {
			return info;
		}
		return Map.of();
	}

	/**
	 * Return the first recognized parameter-schema field on a tool metadata map, or
	 * {@code null} when none of {@link #SCHEMA_KEYS} is present. Classification and
	 * extraction both use this helper so the accepted aliases cannot diverge.
	 */
	private static Map<String, Object> schemaField(Map<String, Object> info) {
		for (String key : SCHEMA_KEYS) {
			if (info.get(key) instanceof Map<?, ?> map) {
				return asMap(map);
			}
		}
		return null;
	}

	private static Map<String, Object> toolsForServer(Map<String, Object> tools, String serverName) {
		if (tools == null) {
			return Map.of();
		}
		Object serverTools = tools.get(serverName);
		if (serverTools instanceof Map<?, ?> map) {
			Map<String, Object> candidate = asMap(map);
			if (!isToolMetadata(candidate)) {
				return candidate;
			}
		}
		return asMap(tools);
	}

	/**
	 * Distinguish one tool's metadata from a server-level envelope. A flat discovery map
	 * keyed by tool name must not be mistaken for an envelope when the tool happens to share
	 * the server's name. Field contents are checked structurally so envelope entries whose
	 * tool names coincide with schema aliases (for example {@code properties} or
	 * {@code inputSchema}) are not misclassified.
	 */
	private static boolean isToolMetadata(Map<String, Object> value) {
		Object jsonSchema = value.get("json_schema");
		if (jsonSchema instanceof Map<?, ?> nested) {
			Map<String, Object> nestedSchema = asMap(nested);
			if (nestedSchema.containsKey("function") || looksLikeJsonSchema(nestedSchema)
					|| looksLikeJsonSchema(asMap(nestedSchema.get("parameters")))) {
				return true;
			}
		}
		if (value.get("description") instanceof String) {
			return true;
		}
		return hasSchemaContent(value);
	}

	/**
	 * True when the map either is itself a schema or carries a recognized schema field whose
	 * value is a schema. Shared by classification and extraction.
	 */
	private static boolean hasSchemaContent(Map<String, Object> value) {
		if (looksLikeJsonSchema(value)) {
			return true;
		}
		Map<String, Object> schema = schemaField(value);
		return schema != null && looksLikeJsonSchema(schema);
	}

	/**
	 * Shared root-schema predicate used both when classifying a discovery entry and when
	 * extracting its parameter schema, so the two decisions cannot drift apart. A bare
	 * {@code properties} map is intentionally not enough: an envelope tool may be named
	 * {@code properties}.
	 */
	private static boolean looksLikeJsonSchema(Map<String, Object> value) {
		return value.get("type") instanceof String || value.get("required") instanceof Collection<?>;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> asMap(Object value) {
		return value instanceof Map<?, ?> map ? (Map<String, Object>) map : new LinkedHashMap<>();
	}

	private static String toJson(Map<String, Object> value) {
		try {
			return MAPPER.writeValueAsString(value);
		}
		catch (Exception ex) {
			throw new IllegalStateException("Unable to serialize MCP tool schema", ex);
		}
	}

}
