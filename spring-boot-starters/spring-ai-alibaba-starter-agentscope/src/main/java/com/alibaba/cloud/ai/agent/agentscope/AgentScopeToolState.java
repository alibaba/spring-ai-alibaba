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
package com.alibaba.cloud.ai.agent.agentscope;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.flow.node.RoutingNode;
import io.agentscope.core.tool.ContextStore;
import org.springframework.ai.chat.model.ToolContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BinaryOperator;

import static com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants.AGENT_CONFIG_CONTEXT_KEY;
import static com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants.AGENT_STATE_CONTEXT_KEY;
import static com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants.AGENT_STATE_FOR_UPDATE_CONTEXT_KEY;

/** One store per invocation. Each tool parameter injection gets an independent snapshot and write set. */
public final class AgentScopeToolState implements ContextStore {

	private static final String STAGED = "agentscope.staged";
	private final OverAllState state;
	private final RunnableConfig config;
	private final String outputKey;
	private final Map<String, BinaryOperator<Object>> reducers;
	private final List<Map<String, Object>> pending = new ArrayList<>();
	private final Map<String, Object> staged = new HashMap<>();

	AgentScopeToolState(OverAllState state, RunnableConfig config, String outputKey,
			Map<String, BinaryOperator<Object>> reducers) {
		this.state = state;
		this.config = config;
		this.outputKey = outputKey;
		this.reducers = reducers;
	}

	/** Read updates from earlier tool rounds without exposing another tool's live write set. */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> staged(ToolContext context) {
		return (Map<String, Object>) context.getContext().getOrDefault(STAGED, Map.of());
	}

	@Override
	public synchronized <T> T get(Class<T> type) {
		if (!contains(type)) {
			return null;
		}
		Map<String, Object> updates = new ConcurrentHashMap<>();
		pending.add(updates);
		return type.cast(new ToolContext(Map.of(
				AGENT_STATE_CONTEXT_KEY, state.snapShot().orElseThrow(),
				AGENT_CONFIG_CONTEXT_KEY, config,
				AGENT_STATE_FOR_UPDATE_CONTEXT_KEY, updates,
				STAGED, Map.copyOf(staged))));
	}

	@Override
	public <T> T get(String key, Class<T> type) {
		return get(type);
	}

	@Override
	public boolean contains(Class<?> type) {
		return type == ToolContext.class;
	}

	@Override
	public boolean contains(String key, Class<?> type) {
		return contains(type);
	}

	// A new model call marks the barrier after the previous batch of parallel tool calls.
	synchronized Map<String, Object> finishRound() {
		Map<String, Object> round = new HashMap<>();
		for (var writes : pending) {
			writes.forEach((key, value) -> {
				if ("messages".equals(key) || key.equals(outputKey) || key.startsWith("_agentscope_")
						|| key.startsWith(RoutingNode.selectionKey(""))) {
					throw new IllegalArgumentException("Reserved tool update key " + key);
				}
				round.merge(key, value, (left, right) -> {
					BinaryOperator<Object> reducer = reducers.get(key);
					if (reducer == null) {
						throw new IllegalStateException("Conflicting tool updates for " + key);
					}
					return Objects.requireNonNull(reducer.apply(left, right), "Null tool reduction for " + key);
				});
			});
		}
		pending.clear();
		staged.putAll(round);
		return new HashMap<>(staged);
	}
}
