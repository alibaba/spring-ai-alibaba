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

import com.alibaba.cloud.ai.sandbox.ToolkitInit;
import com.alibaba.cloud.ai.sandbox.tools.mcp.SaaMCPTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpSandboxToolsTest {

	@Test
	void registersServersAndWrapsToolsWithWhitelistAndBlacklist() {
		RecordingSession session = new RecordingSession();
		Map<String, Object> config = Map.of("mcpServers", Map.of("weather", Map.of()));
		Map<String, Object> forecast = Map.of("json_schema", Map.of("function",
				Map.of("description", "Get forecast", "parameters",
						Map.of("type", "object", "properties", Map.of("city", Map.of("type", "string")),
								"required", List.of("city")))));
		Map<String, Object> alerts = Map.of("json_schema",
				Map.of("function", Map.of("description", "Get alerts")));
		session.toolsByName.put("weather", Map.of("forecast", forecast, "alerts", alerts));

		List<SaaMCPTool> all = McpSandboxTools.create(session, config);
		assertEquals(2, all.size());
		assertEquals(1, session.registered);
		assertEquals(Map.of("mcpServers", Map.of("weather", Map.of())), session.lastRegistered);

		List<SaaMCPTool> filtered = McpSandboxTools.create(session, config, Set.of("forecast"), Set.of());
		assertEquals(1, filtered.size());
		assertEquals("forecast", filtered.get(0).getSchema().name());
		String inputSchema = filtered.get(0).getSchema().inputSchema();
		assertTrue(inputSchema.contains("\"properties\""));
		assertTrue(inputSchema.contains("\"required\""));
		assertFalse(inputSchema.contains("\"parameters\""));
		ToolCallback callback = filtered.get(0).buildTool();
		assertEquals(inputSchema, callback.getToolDefinition().inputSchema());
		assertFalse(callback.getToolDefinition().inputSchema().contains("\"parameters\""));

		List<SaaMCPTool> noAlerts = McpSandboxTools.create(session, config, Set.of(), Set.of("alerts"));
		assertEquals(1, noAlerts.size());
		assertEquals("forecast", noAlerts.get(0).getSchema().name());
	}

	@Test
	void toolkitMcpFactoryReturnsCallbacksThatCallTheSession() {
		RecordingSession session = new RecordingSession();
		Map<String, Object> config = Map.of("mcpServers", Map.of("weather", Map.of()));
		session.toolsByName.put("weather", Map.of("forecast",
				Map.of("json_schema", Map.of("function", Map.of("description", "Get forecast")))));
		session.results.put("forecast", "sunny");

		List<ToolCallback> callbacks = ToolkitInit.getMcpTools(session, config);
		assertEquals(1, callbacks.size());
		ToolCallback callback = callbacks.get(0);
		assertEquals("forecast", callback.getToolDefinition().name());
		String result = callback.call("{}", new ToolContext(Map.of()));
		assertTrue(result.contains("sunny"));
		assertEquals("forecast", session.lastCalledName);
	}

	@Test
	void handlesFlatToolMapWhenServerAndToolShareName() {
		RecordingSession session = new RecordingSession();
		Map<String, Object> config = Map.of("mcpServers", Map.of("fetch", Map.of()));
		Map<String, Object> fetch = Map.of("json_schema", Map.of("function",
				Map.of("description", "Fetch a URL", "parameters", Map.of("type", "object"))));
		session.toolsByName.put("fetch", Map.of("fetch", fetch));

		List<SaaMCPTool> tools = McpSandboxTools.create(session, config, Set.of("fetch"), Set.of());
		assertEquals(1, tools.size());
		assertEquals("fetch", tools.get(0).getSchema().name());
		assertTrue(tools.get(0).getSchema().inputSchema().contains("\"type\""));
	}

	@Test
	void handlesRootSchemaFlatMapWhenServerAndToolShareName() {
		RecordingSession session = new RecordingSession();
		Map<String, Object> config = Map.of("mcpServers", Map.of("fetch", Map.of()));
		session.toolsByName.put("fetch", Map.of("fetch", Map.of("type", "object",
				"properties", Map.of("url", Map.of("type", "string")), "required", List.of("url"))));

		List<SaaMCPTool> tools = McpSandboxTools.create(session, config, Set.of("fetch"), Set.of());
		assertEquals(1, tools.size());
		assertEquals("fetch", tools.get(0).getSchema().name());
		ToolCallback callback = tools.get(0).buildTool();
		assertTrue(callback.getToolDefinition().inputSchema().contains("\"properties\""));
		assertTrue(callback.getToolDefinition().inputSchema().contains("\"required\""));
	}

	@Test
	void handlesParametersAliasFlatMapWhenServerAndToolShareName() {
		RecordingSession session = new RecordingSession();
		Map<String, Object> config = Map.of("mcpServers", Map.of("fetch", Map.of()));
		session.toolsByName.put("fetch", Map.of("fetch", Map.of("parameters", Map.of("type", "object"))));

		List<SaaMCPTool> tools = McpSandboxTools.create(session, config, Set.of("fetch"), Set.of());
		assertEquals(1, tools.size());
		assertEquals("fetch", tools.get(0).getSchema().name());
		assertTrue(tools.get(0).getSchema().inputSchema().contains("\"type\""));
	}

	@Test
	void unwrapsServerEnvelopeForSchemaNamedTools() {
		Map<String, Map<String, Object>> toolsByName = Map.of(
				"properties", Map.of("inputSchema", Map.of("type", "object")),
				"inputSchema", Map.of("json_schema",
						Map.of("function", Map.of("description", "Input schema tool",
								"parameters", Map.of("type", "object")))),
				"json_schema", Map.of("description", "JSON schema tool",
						"inputSchema", Map.of("type", "object")));

		for (Map.Entry<String, Map<String, Object>> entry : toolsByName.entrySet()) {
			String toolName = entry.getKey();
			RecordingSession session = new RecordingSession();
			Map<String, Object> config = Map.of("mcpServers", Map.of("docs", Map.of()));
			session.toolsByName.put("docs", Map.of("docs", Map.of(toolName, entry.getValue())));

			List<SaaMCPTool> tools = McpSandboxTools.create(session, config, Set.of(toolName), Set.of());
			assertEquals(1, tools.size(), toolName);
			assertEquals(toolName, tools.get(0).getSchema().name());
			assertTrue(tools.get(0).getSchema().inputSchema().contains("\"type\""), toolName);
		}
	}

	@Test
	void unwrapsServerEnvelope() {
		RecordingSession session = new RecordingSession();
		Map<String, Object> config = Map.of("mcpServers", Map.of("fetch", Map.of()));
		Map<String, Object> fetch = Map.of("json_schema", Map.of("function",
				Map.of("description", "Fetch a URL", "parameters", Map.of("type", "object"))));
		session.toolsByName.put("fetch", Map.of("fetch", Map.of("fetch", fetch)));

		List<SaaMCPTool> all = McpSandboxTools.create(session, config);
		assertEquals(1, all.size());
		assertEquals("fetch", all.get(0).getSchema().name());
		assertEquals("Fetch a URL", all.get(0).getSchema().description());
	}

	@Test
	void preservesTopLevelDescriptionAndInputSchemaAlias() {
		RecordingSession session = new RecordingSession();
		Map<String, Object> config = Map.of("mcpServers", Map.of("docs", Map.of()));
		Map<String, Object> search = Map.of("description", "Search the documentation",
				"input_schema", Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string")),
						"required", List.of("query")));
		session.toolsByName.put("docs", Map.of("search", search));

		List<SaaMCPTool> tools = McpSandboxTools.create(session, config, Set.of("search"), Set.of());
		assertEquals(1, tools.size());
		assertEquals("Search the documentation", tools.get(0).getSchema().description());
		ToolCallback callback = tools.get(0).buildTool();
		assertEquals("Search the documentation", callback.getToolDefinition().description());
		assertTrue(callback.getToolDefinition().inputSchema().contains("\"properties\""));
		assertTrue(callback.getToolDefinition().inputSchema().contains("\"required\""));
	}

	@Test
	void preservesJsonSchemaParametersMetadata() {
		RecordingSession session = new RecordingSession();
		Map<String, Object> config = Map.of("mcpServers", Map.of("search", Map.of()));
		Map<String, Object> search = Map.of("json_schema",
				Map.of("parameters", Map.of("type", "object",
						"properties", Map.of("query", Map.of("type", "string")), "required", List.of("query"))));
		session.toolsByName.put("search", Map.of("search", search));

		List<SaaMCPTool> tools = McpSandboxTools.create(session, config, Set.of("search"), Set.of());
		assertEquals(1, tools.size());
		assertEquals("search", tools.get(0).getSchema().name());
		assertTrue(tools.get(0).buildTool().getToolDefinition().inputSchema().contains("\"properties\""));
	}

	@Test
	void preservesDirectJsonSchemaMetadata() {
		RecordingSession session = new RecordingSession();
		Map<String, Object> config = Map.of("mcpServers", Map.of("search", Map.of()));
		Map<String, Object> search = Map.of("description", "Search docs", "json_schema", Map.of("type", "object",
				"properties", Map.of("query", Map.of("type", "string")), "required", List.of("query")));
		session.toolsByName.put("search", Map.of("search", search));

		List<SaaMCPTool> tools = McpSandboxTools.create(session, config, Set.of("search"), Set.of());
		assertEquals(1, tools.size());
		assertEquals("search", tools.get(0).getSchema().name());
		ToolCallback callback = tools.get(0).buildTool();
		assertEquals("Search docs", callback.getToolDefinition().description());
		assertTrue(callback.getToolDefinition().inputSchema().contains("\"properties\""));
		assertTrue(callback.getToolDefinition().inputSchema().contains("\"required\""));
	}

	@Test
	void rejectsNonMapMcpServersEntry() {
		RecordingSession session = new RecordingSession();
		assertThrows(IllegalArgumentException.class,
				() -> McpSandboxTools.create(session, Map.<String, Object>of("mcpServers", "not-a-map")));
	}

	@Test
	void rejectsConfigWithoutMcpServersEntry() {
		RecordingSession session = new RecordingSession();
		assertThrows(IllegalArgumentException.class,
				() -> McpSandboxTools.create(session, Map.of("servers", Map.of())));
	}

	private static final class RecordingSession implements SandboxSession {

		private final Map<String, Map<String, Object>> toolsByName = new java.util.HashMap<>();

		private final Map<String, String> results = new java.util.HashMap<>();

		private int registered;

		private Map<String, Object> lastRegistered;

		private String lastCalledName;

		@Override
		public SandboxType type() {
			return SandboxType.BASE;
		}

		@Override
		public String callTool(String name, Map<String, Object> arguments) {
			this.lastCalledName = name;
			return this.results.getOrDefault(name, "");
		}

		@Override
		public Map<String, Object> addMcpServers(Map<String, Object> serverConfigs, boolean overwrite) {
			this.registered++;
			this.lastRegistered = serverConfigs;
			return Map.of();
		}

		@Override
		public Map<String, Object> listTools(String toolType) {
			return toolsByName.getOrDefault(toolType, Map.of());
		}

	}

}
