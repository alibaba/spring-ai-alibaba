/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph.agent.interceptor;

import com.alibaba.cloud.ai.graph.agent.model.ModelTarget;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Request object for model calls.
 * Contains all information needed to make a model invocation.
 */
public class ModelRequest {
	private final SystemMessage systemMessage;
	private final Map<String, Object> context;
	private final List<Message> messages;
	private final ToolCallingChatOptions options;
	private final ModelTarget modelTarget;
	private final List<String> tools;
	private final List<ToolCallback> registeredToolCallbacks;
	private final Set<String> contextSourceTools;
	private final boolean toolSelectionSpecified;
	// dynamic tool callbacks for current request.
	private final List<ToolCallback> dynamicToolCallbacks;

	// tool descriptions for tool selection, mapping tool name to description.
	private final Map<String, String> toolDescriptions;

	public ModelRequest(SystemMessage systemMessage, List<Message> messages, ToolCallingChatOptions options,
			List<String> tools, List<ToolCallback> dynamicToolCallbacks, Map<String, String> toolDescriptions,
			Map<String, Object> context) {
		this(systemMessage, messages, options, tools, dynamicToolCallbacks, toolDescriptions, context, tools != null, null,
				List.of(), Set.of());
	}

	private ModelRequest(SystemMessage systemMessage, List<Message> messages, ToolCallingChatOptions options,
			List<String> tools, List<ToolCallback> dynamicToolCallbacks, Map<String, String> toolDescriptions,
			Map<String, Object> context, boolean toolSelectionSpecified, ModelTarget modelTarget,
			List<ToolCallback> registeredToolCallbacks, Set<String> contextSourceTools) {
		this.systemMessage = systemMessage;
		this.messages = messages == null ? null : new ArrayList<>(messages);
		this.options = options;
		this.modelTarget = modelTarget;
		this.tools = tools != null ? tools : List.of();
		this.registeredToolCallbacks = registeredToolCallbacks;
		this.contextSourceTools = contextSourceTools;
		this.toolSelectionSpecified = toolSelectionSpecified;
		this.dynamicToolCallbacks = dynamicToolCallbacks;
		this.toolDescriptions = toolDescriptions;
		this.context = context;
	}

	public static Builder builder() {
		return new Builder();
	}

	public static Builder builder(ModelRequest request) {
		Builder builder = new Builder()
				.systemMessage(request.systemMessage)
				.messages(request.messages)
				.options(request.options)
				.modelTarget(request.modelTarget)
				.availableTools(request.tools)
				.registeredToolCallbacks(request.registeredToolCallbacks)
				.contextSourceTools(request.contextSourceTools)
				.dynamicToolCallbacks(request.dynamicToolCallbacks)
				.toolDescriptions(request.toolDescriptions)
				.context(request.context);
		builder.toolSelectionSpecified = request.toolSelectionSpecified;
		return builder;
	}

	public List<Message> getMessages() {
		return messages;
	}

	public SystemMessage getSystemMessage() {
		return systemMessage;
	}

	public ToolCallingChatOptions getOptions() {
		return options;
	}

	public ModelTarget getModelTarget() {
		return this.modelTarget;
	}

	public List<String> getTools() {
		return tools;
	}

	public boolean hasToolSelection() {
		return toolSelectionSpecified;
	}

	/** Registered callbacks for tool selection when the model has no tool-calling options. */
	public List<ToolCallback> getRegisteredToolCallbacks() {
		return registeredToolCallbacks;
	}

	/** Registered context sources, subject to the current tool selection. */
	public Set<String> getContextSourceTools() {
		return contextSourceTools;
	}

	public List<ToolCallback> getDynamicToolCallbacks() {
		return dynamicToolCallbacks;
	}

	public Map<String, String> getToolDescriptions() {
		return toolDescriptions;
	}

	public Map<String, Object> getContext() {
		return context;
	}

	public static class Builder {
		private SystemMessage systemMessage;
		private List<Message> messages;
		private ToolCallingChatOptions options;
		private ModelTarget modelTarget;
		private List<String> tools = List.of();
		private List<ToolCallback> registeredToolCallbacks = List.of();
		private Set<String> contextSourceTools = Set.of();
		private boolean toolSelectionSpecified;
		private List<ToolCallback> dynamicToolCallbacks = List.of();

		private Map<String, String> toolDescriptions = new HashMap<>();

		private Map<String, Object> context = new HashMap<>();

		public Builder systemMessage(SystemMessage systemMessage) {
			this.systemMessage = systemMessage;
			return this;
		}

		public Builder messages(List<Message> messages) {
			this.messages = messages;
			return this;
		}

		public Builder options(ToolCallingChatOptions options) {
			this.options = options;
			return this;
		}

		public Builder modelTarget(ModelTarget modelTarget) {
			this.modelTarget = modelTarget;
			return this;
		}

		/**
		 * Select the tools for the request. An empty selection disables tools.
		 */
		public Builder tools(List<String> tools) {
			if (tools != null) {
				availableTools(tools);
				this.toolSelectionSpecified = true;
			}
			return this;
		}

		/**
		 * Provide the default tool names for model interceptors before any selection.
		 */
		public Builder availableTools(List<String> tools) {
			this.tools = new ArrayList<>(tools);
			this.toolSelectionSpecified = false;
			return this;
		}

		public Builder registeredToolCallbacks(List<ToolCallback> registeredToolCallbacks) {
			this.registeredToolCallbacks = List.copyOf(registeredToolCallbacks);
			return this;
		}

		public Builder contextSourceTools(Set<String> contextSourceTools) {
			this.contextSourceTools = Set.copyOf(contextSourceTools);
			return this;
		}

		public Builder dynamicToolCallbacks(List<ToolCallback> dynamicToolCallbacks) {
			if (dynamicToolCallbacks != null) {
				this.dynamicToolCallbacks = new ArrayList<>(dynamicToolCallbacks);
			}
			return this;
		}

		public Builder toolDescriptions(Map<String, String> toolDescriptions) {
			if (toolDescriptions != null) {
				this.toolDescriptions = new HashMap<>(toolDescriptions);
			}
			return this;
		}

		public Builder context(Map<String, Object> context) {
			if (context != null) {
				this.context = new HashMap<>(context);
			}
			return this;
		}

		public ModelRequest build() {
			return new ModelRequest(systemMessage, messages, options, tools, dynamicToolCallbacks, toolDescriptions,
					context, toolSelectionSpecified, modelTarget, registeredToolCallbacks, contextSourceTools);
		}
	}
}

