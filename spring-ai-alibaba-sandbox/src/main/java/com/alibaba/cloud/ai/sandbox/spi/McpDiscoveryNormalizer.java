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

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Single normalization entry point for backend MCP discovery responses.
 *
 * <p>A response is either a flat map keyed by tool name ({@code {toolName: metadata}}) or a
 * server envelope ({@code {serverName: {toolName: metadata}}}). When both interpretations
 * are structurally valid, the flat interpretation wins; this keeps tools whose name equals
 * the server name working.
 *
 * <p>Accepted tool metadata shapes:
 * <ul>
 * <li>AgentScope Runtime: {@code {"json_schema":{"function":{"description":...,"parameters":...}}}}</li>
 * <li>direct {@code json_schema} schema or {@code json_schema.parameters}</li>
 * <li>native MCP: top-level {@code description} plus {@code inputSchema}/{@code input_schema}</li>
 * <li>top-level {@code parameters} alias or a root JSON Schema</li>
 * </ul>
 * Metadata fields are parsed once into a typed result, so classification and schema
 * extraction can never disagree.
 */
final class McpDiscoveryNormalizer {

	private static final List<String> SCHEMA_KEYS = List.of("inputSchema", "input_schema", "parameters");

	private McpDiscoveryNormalizer() {
	}

	static List<SandboxToolDiscovery> normalize(Map<String, Object> response, String serverName) {
		if (response == null || response.isEmpty()) {
			return List.of();
		}
		List<SandboxToolDiscovery> flat = parseToolMap(response);
		if (flat != null) {
			return flat;
		}
		Object envelope = response.get(serverName);
		if (envelope instanceof Map<?, ?> map) {
			List<SandboxToolDiscovery> wrapped = parseToolMap(asMap(map));
			if (wrapped != null) {
				return wrapped;
			}
		}
		throw new IllegalArgumentException(
				"Unrecognized MCP tool discovery response for server '" + serverName + "'");
	}

	private static List<SandboxToolDiscovery> parseToolMap(Map<String, Object> toolMap) {
		List<SandboxToolDiscovery> tools = new ArrayList<>(toolMap.size());
		for (Map.Entry<String, Object> entry : toolMap.entrySet()) {
			ParsedMetadata metadata = parseMetadata(entry.getValue());
			if (metadata == null) {
				return null;
			}
			tools.add(new SandboxToolDiscovery(entry.getKey(), metadata.description(), metadata.schema()));
		}
		return tools;
	}

	private static ParsedMetadata parseMetadata(Object raw) {
		if (!(raw instanceof Map<?, ?> map)) {
			return null;
		}
		Map<String, Object> info = asMap(map);
		Map<String, Object> function = null;
		Map<String, Object> schema = null;
		Object description = null;
		boolean jsonSchemaRecognized = false;
		if (info.get("json_schema") instanceof Map<?, ?> jsonSchemaMap) {
			Map<String, Object> jsonSchema = asMap(jsonSchemaMap);
			if (jsonSchema.get("function") instanceof Map<?, ?> functionMap) {
				function = asMap(functionMap);
				description = function.get("description");
				schema = asSchema(function.get("parameters"));
				jsonSchemaRecognized = true;
			}
			if (schema == null) {
				schema = asSchema(jsonSchema.get("parameters"));
			}
			if (schema == null && isJsonSchema(jsonSchema)) {
				schema = jsonSchema;
			}
			if (schema != null) {
				jsonSchemaRecognized = true;
			}
		}
		if (!(description instanceof String text) || text.isBlank()) {
			description = info.get("description");
		}
		if (schema == null) {
			schema = schemaField(info);
		}
		if (schema == null && isJsonSchema(info)) {
			schema = info;
		}
		if (!jsonSchemaRecognized && schema == null && !(description instanceof String)) {
			return null;
		}
		String descriptionText = description instanceof String text ? text : "";
		return new ParsedMetadata(descriptionText, schema == null ? Map.of() : schema);
	}

	private static Map<String, Object> asSchema(Object candidate) {
		if (!(candidate instanceof Map<?, ?> map)) {
			return null;
		}
		Map<String, Object> schema = asMap(map);
		return schema.isEmpty() || isJsonSchema(schema) ? schema : null;
	}

	private static Map<String, Object> schemaField(Map<String, Object> info) {
		for (String key : SCHEMA_KEYS) {
			Map<String, Object> schema = asSchema(info.get(key));
			if (schema != null) {
				return schema;
			}
		}
		return null;
	}

	private static boolean isJsonSchema(Map<String, Object> value) {
		return value.get("type") instanceof String || value.get("required") instanceof Collection<?>;
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> asMap(Object value) {
		return value instanceof Map<?, ?> map ? (Map<String, Object>) map : new LinkedHashMap<>();
	}

	private record ParsedMetadata(String description, Map<String, Object> schema) {
	}

}
