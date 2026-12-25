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
 * <p>Raw discovery responses are delegated to {@link McpDiscoveryNormalizer}, which is the
 * single place that understands backend wire shapes. Callbacks only consume the typed
 * {@link SandboxToolDiscovery} result.
 */
public final class McpSandboxTools {

	private static final ObjectMapper MAPPER = new ObjectMapper();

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
			List<SandboxToolDiscovery> discoveredTools = McpDiscoveryNormalizer
				.normalize(session.listTools(serverName), serverName);
			for (SandboxToolDiscovery discovered : discoveredTools) {
				String toolName = discovered.name();
				if (!allowed.isEmpty() && !allowed.contains(toolName)) {
					continue;
				}
				if (denied.contains(toolName)) {
					continue;
				}
				SaaMCPTool tool = new SaaMCPTool(new SandboxToolSchema(toolName, toolName,
						discovered.description(), toJson(discovered.inputSchema())));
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

	private static String toJson(Map<String, Object> value) {
		try {
			return MAPPER.writeValueAsString(value);
		}
		catch (Exception ex) {
			throw new IllegalStateException("Unable to serialize MCP tool schema", ex);
		}
	}

}
