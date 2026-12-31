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

package com.alibaba.cloud.ai.sandbox.tools.mcp;

import com.alibaba.cloud.ai.sandbox.BaseSandboxAwareTool;
import com.alibaba.cloud.ai.sandbox.RuntimeFunctionToolCallback;
import com.alibaba.cloud.ai.sandbox.spi.SandboxToolSchema;
import org.springframework.ai.chat.model.ToolContext;

import java.util.Map;

/**
 * Spring AI callback for an MCP tool hosted inside a sandbox session.
 *
 * <p>The tool is identified by its schema; execution is delegated to the session through
 * {@code callTool(<mcp tool name>, arguments)}.
 */
public class SaaMCPTool extends BaseSandboxAwareTool<Map<String, Object>, SaaMCPTool.MCPToolResponse> {

	public SaaMCPTool(SandboxToolSchema schema) {
		super(schema);
	}

	@Override
	public MCPToolResponse apply(Map<String, Object> arguments, ToolContext toolContext) {
		try {
			String result = requireSession().callTool(this.schema.wireName(), arguments == null ? Map.of() : arguments);
			return new MCPToolResponse(result, "MCP tool execution completed");
		}
		catch (Exception e) {
			logger.error("MCP tool execution error: {}", e.getMessage());
			return new MCPToolResponse("Error", "MCP tool execution error: " + e.getMessage());
		}
	}

	public record MCPToolResponse(String result, String message) {
		public MCPToolResponse(String result, String message) {
			this.result = result;
			this.message = message;
		}
	}

	public RuntimeFunctionToolCallback<?, ?> buildTool() {
		return buildTool(Map.class);
	}

}
