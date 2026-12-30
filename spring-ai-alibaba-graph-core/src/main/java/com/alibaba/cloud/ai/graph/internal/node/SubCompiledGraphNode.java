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

package com.alibaba.cloud.ai.graph.internal.node;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.SubGraphNode;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static com.alibaba.cloud.ai.graph.internal.node.ResumableSubGraphAction.outputKeyToParent;

public class SubCompiledGraphNode extends Node implements SubGraphNode {
	private final CompiledGraph subGraph;
	private final String outputKey;
	private final UnaryOperator<RunnableConfig> configure;
	private final Set<String> inputKeys;
	private final Set<String> outputKeys;
	private final Function<OverAllState, Map<String, Object>> inputMapper;
	private final UnaryOperator<Map<String, Object>> outputMapper;
	private final ActionFactory defaultActionFactory;

	/**
	 * Sentinel {@link ReplaceStrategy} instance (exact {@code ReplaceStrategy.class}) used
	 * for framework-generated output keys so flattening and separately compiled parent graphs
	 * can distinguish generated keys from explicit user-declared strategies without breaking
	 * exact-class replacement optimizations.
	 */
	private static final KeyStrategy GENERATED_OUTPUT_KEY_STRATEGY = new ReplaceStrategy();

	public SubCompiledGraphNode(String id, CompiledGraph subGraph, Function<OverAllState, Map<String, Object>> inputs,
			UnaryOperator<Map<String, Object>> outputs) {
		this(id, subGraph, UnaryOperator.identity(), null, Set.of(), Objects.requireNonNull(inputs),
				Objects.requireNonNull(outputs));
	}

	public SubCompiledGraphNode(String id, CompiledGraph subGraph) {
		this(id, subGraph, UnaryOperator.identity());
	}

	public SubCompiledGraphNode(String id, CompiledGraph subGraph, UnaryOperator<RunnableConfig> configure) {
		this(id, subGraph, configure, null, null);
	}

	public SubCompiledGraphNode(String id, CompiledGraph subGraph, Set<String> inputKeys, Set<String> outputKeys) {
		this(id, subGraph, UnaryOperator.identity(), Set.copyOf(inputKeys), Set.copyOf(outputKeys));
	}

	private SubCompiledGraphNode(String id, CompiledGraph subGraph, UnaryOperator<RunnableConfig> configure,
			Set<String> inputKeys, Set<String> outputKeys) {
		this(id, subGraph, configure, inputKeys, outputKeys, null, null);
	}

	private SubCompiledGraphNode(String id, CompiledGraph subGraph, UnaryOperator<RunnableConfig> configure,
			Set<String> inputKeys, Set<String> outputKeys,
			Function<OverAllState, Map<String, Object>> inputMapper, UnaryOperator<Map<String, Object>> outputMapper) {
		this(id, createActionFactory(Objects.requireNonNull(id, "id cannot be null"), subGraph, configure, inputKeys,
				outputKeys, inputMapper, outputMapper), true, subGraph, configure, inputKeys, outputKeys, inputMapper,
				outputMapper);
	}

	private SubCompiledGraphNode(String id, ActionFactory actionFactory, boolean isDefaultFactory,
			CompiledGraph subGraph, UnaryOperator<RunnableConfig> configure, Set<String> inputKeys,
			Set<String> outputKeys, Function<OverAllState, Map<String, Object>> inputMapper,
			UnaryOperator<Map<String, Object>> outputMapper) {
		super(Objects.requireNonNull(id, "id cannot be null"), actionFactory);
		this.subGraph = subGraph;
		this.outputKey = outputKeyToParent(id);
		this.configure = configure;
		this.inputKeys = inputKeys;
		this.outputKeys = outputKeys;
		this.inputMapper = inputMapper;
		this.outputMapper = outputMapper;
		this.defaultActionFactory = isDefaultFactory ? actionFactory : null;
	}

	private static ActionFactory createActionFactory(String id, CompiledGraph subGraph,
			UnaryOperator<RunnableConfig> configure, Set<String> inputKeys, Set<String> outputKeys,
			Function<OverAllState, Map<String, Object>> inputMapper, UnaryOperator<Map<String, Object>> outputMapper) {
		return config -> new SubCompiledGraphNodeAction(id, config, subGraph, configure, inputKeys,
				outputMapper != null ? null : outputKeys, inputMapper, outputMapper);
	}

	public static KeyStrategy generatedOutputKeyStrategy() {
		return GENERATED_OUTPUT_KEY_STRATEGY;
	}

	public static boolean isGeneratedOutputKeyStrategy(KeyStrategy strategy) {
		return strategy == GENERATED_OUTPUT_KEY_STRATEGY;
	}

	@Override
	public SubCompiledGraphNode withIdUpdated(Function<String, String> newId) {
		String oldId = id();
		String updatedId = Objects.requireNonNull(newId.apply(oldId), "id cannot be null");
		ActionFactory currentFactory = actionFactory();
		if (currentFactory != defaultActionFactory) {
			ActionFactory reboundFactory = rebindCustomActionFactory(currentFactory, oldId, updatedId);
			return new SubCompiledGraphNode(updatedId, reboundFactory, false, subGraph, configure, inputKeys,
					outputKeys, inputMapper, outputMapper);
		}
		return new SubCompiledGraphNode(updatedId, subGraph, configure, inputKeys, outputKeys, inputMapper,
				outputMapper);
	}

	private static ActionFactory rebindCustomActionFactory(ActionFactory delegate, String oldId, String updatedId) {
		if (delegate == null || Objects.equals(oldId, updatedId)) {
			return delegate;
		}
		return new ActionFactory() {
			@Override
			public com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig apply(
					com.alibaba.cloud.ai.graph.CompileConfig config)
					throws com.alibaba.cloud.ai.graph.exception.GraphStateException {
				var action = delegate.apply(config);
				if (action instanceof SubCompiledGraphNodeAction compiled
						&& Objects.equals(compiled.nodeId(), oldId)) {
					return new SubCompiledGraphNodeAction(updatedId, compiled.parentCompileConfig(),
							compiled.subGraph(), compiled.configure(), compiled.inputKeys(), compiled.outputKeys(),
							compiled.inputMapper(), compiled.outputMapper());
				}
				return action;
			}

			@Override
			public void validateConfiguration(com.alibaba.cloud.ai.graph.CompileConfig config,
					Map<String, KeyStrategy> strategies) {
				delegate.validateConfiguration(config, strategies);
			}
		};
	}

	public String outputKey() {
		return outputKey;
	}

	@Override
	public StateGraph subGraph() {
		return subGraph.stateGraph;
	}

	@Override
	public Map<String, KeyStrategy> keyStrategies() {
		var strategies = new HashMap<>(subGraph.getKeyStrategyMap());
		strategies.values().removeIf(SubCompiledGraphNode::isGeneratedOutputKeyStrategy);
		if (outputKeys != null) {
			strategies.keySet().retainAll(outputKeys);
		}
		strategies.putIfAbsent(outputKey, generatedOutputKeyStrategy());
		return strategies;
	}

}
