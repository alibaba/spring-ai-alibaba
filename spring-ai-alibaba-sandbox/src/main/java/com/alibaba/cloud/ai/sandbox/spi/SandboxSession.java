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

import java.util.Map;

/**
 * One isolated sandbox execution handle for a single user/session isolation boundary.
 *
 * <p>Tool adapters in this module only talk to this interface. A backend decides how a
 * session is hosted: the bundled AgentScope Runtime adapter talks to Docker backed
 * sandboxes, while remote sandbox control planes, Kubernetes, or AgentScope 2.x
 * harness sandboxes can be plugged in without changing any tool callback.
 *
 * <p>Implementations are expected to be safe for sequential use by one agent. Tool
 * callbacks created for the same session may be invoked concurrently by an agent that
 * emits parallel tool calls; implementations that are not thread safe must serialize
 * themselves or callers must provide one session per invocation.
 */
public interface SandboxSession extends AutoCloseable {

	/** The capability family this session was opened for. */
	SandboxType type();

	/**
	 * Invoke a sandbox tool using the wire name understood by the sandbox server, for
	 * example {@code read_file}, {@code browser_navigate}, or {@code run_ipython_cell}.
	 * Callers normally obtain the wire name from {@link SandboxToolDefinitions}.
	 * @param name wire tool name
	 * @param arguments tool arguments; never {@code null}
	 * @return tool result as returned by the sandbox server
	 */
	String callTool(String name, Map<String, Object> arguments);

	/**
	 * Register MCP servers inside the sandbox so their tools become callable through
	 * {@link #callTool(String, Map)}.
	 * @param serverConfigs MCP server configuration in AgentScope Runtime format
	 * @param overwrite whether to replace an existing registration
	 * @return backend response; may be empty when unsupported
	 */
	Map<String, Object> addMcpServers(Map<String, Object> serverConfigs, boolean overwrite);

	/**
	 * List tools registered in the sandbox.
	 *
	 * <p>For built-in tools callers pass a tool type; for MCP discovery callers pass the
	 * MCP server name and expect metadata keyed by tool name, either flat
	 * ({@code {toolName: metadata}}) or wrapped by server name
	 * ({@code {serverName: {toolName: metadata}}}). Tool metadata follows the AgentScope
	 * Runtime discovery shape
	 * {@code {"json_schema":{"function":{"description":...,"parameters":<JSON Schema>}}}},
	 * with {@code inputSchema}, {@code input_schema}, or a root-level schema accepted as
	 * fallbacks. Backends using a different discovery format should normalize it to this
	 * contract.
	 * @param toolType built-in tool type or MCP server name; may be {@code null}
	 * @return tool metadata; may be empty
	 */
	Map<String, Object> listTools(String toolType);

	@Override
	default void close() {
	}

}
