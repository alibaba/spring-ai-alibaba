/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.examples.multiagents.agentscope.tools;

import com.alibaba.cloud.ai.examples.multiagents.agentscope.state.AgentScopeStateConstants;
import com.alibaba.cloud.ai.graph.agent.tool.StateAwareToolCallback;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

/**
 * Handoff tool for the sales agent: transfers the conversation to the support agent.
 * Updates {@code active_agent} so the parent graph routes to the support agent.
 * Uses {@code returnDirect=true} so the agent exits immediately after the tool.
 */
public final class TransferToSupportTool implements StateAwareToolCallback {

	public static final TransferToSupportTool INSTANCE = new TransferToSupportTool();

	private TransferToSupportTool() {
	}

	@Override
	public ToolDefinition getToolDefinition() {
		// Spring AI and AgentScope use different JSON Schema generators. This tool takes no arguments.
		return ToolDefinition.builder().name("transfer_to_support")
				.description("Transfer technical issues, troubleshooting or account problems to the support agent.")
				.inputSchema("{\"type\":\"object\",\"properties\":{}}").build();
	}

	@Override
	public ToolMetadata getToolMetadata() {
		return ToolMetadata.builder().returnDirect(true).build();
	}

	@Override
	public String call(String arguments) {
		throw new IllegalStateException("A graph ToolContext is required to transfer to support");
	}

	@Override
	public String call(String arguments, ToolContext toolContext) {
		return transferToSupport(toolContext);
	}

	public String transferToSupport(ToolContext toolContext) {
		ToolContextHelper.getStateForUpdate(toolContext).orElseThrow()
				.put(AgentScopeStateConstants.ACTIVE_AGENT, AgentScopeStateConstants.SUPPORT_AGENT);
		return "Transferred to support agent from sales agent.";
	}

	/**
	 * Returns the tool callback for use by the sales agent (sales → support handoff).
	 */
	public static ToolCallback[] tool() {
		return new ToolCallback[] { INSTANCE };
	}
}
