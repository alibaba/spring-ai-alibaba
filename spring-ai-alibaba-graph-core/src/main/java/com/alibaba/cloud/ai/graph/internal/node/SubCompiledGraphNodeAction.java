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

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.CompiledGraph.CheckpointFork;
import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.GraphRunnerContext;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.OverAllStateBuilder;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointWrite;
import com.alibaba.cloud.ai.graph.checkpoint.ChildCheckpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStateValues;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static com.alibaba.cloud.ai.graph.internal.node.ResumableSubGraphAction.childConfig;
import static com.alibaba.cloud.ai.graph.internal.node.ResumableSubGraphAction.outputKeyToParent;
import static com.alibaba.cloud.ai.graph.internal.node.ResumableSubGraphAction.resumeSubGraphId;
import static com.alibaba.cloud.ai.graph.internal.node.ResumableSubGraphAction.selectChildCheckpoint;
import static com.alibaba.cloud.ai.graph.internal.node.ResumableSubGraphAction.shouldResume;
import static com.alibaba.cloud.ai.graph.internal.node.ResumableSubGraphAction.untrackedInputs;

/**
 * Represents an action to perform a subgraph on a given state with a specific
 * configuration.
 *
 * <p>
 * This record encapsulates the behavior required to execute a compiled graph using a
 * provided state. It implements the {@link AsyncNodeActionWithConfig} interface, ensuring
 * that the execution is handled asynchronously with the ability to configure settings.
 * </p>
 *
 * {@link OverAllState}.
 *
 * @param subGraph sub graph instance
 * @see CompiledGraph
 * @see AsyncNodeActionWithConfig
 */
public record SubCompiledGraphNodeAction(String nodeId, CompileConfig parentCompileConfig,
		CompiledGraph subGraph, UnaryOperator<RunnableConfig> configure, Set<String> inputKeys, Set<String> outputKeys,
		Function<OverAllState, Map<String, Object>> inputMapper, UnaryOperator<Map<String, Object>> outputMapper)
		implements AsyncNodeActionWithConfig, ResumableSubGraphAction {

	public SubCompiledGraphNodeAction(String nodeId, CompileConfig parentCompileConfig, CompiledGraph subGraph,
			UnaryOperator<RunnableConfig> configure, Set<String> inputKeys, Set<String> outputKeys) {
		this(nodeId, parentCompileConfig, subGraph, configure, inputKeys, outputKeys, null, null);
	}

	public SubCompiledGraphNodeAction(String nodeId, CompileConfig parentCompileConfig, CompiledGraph subGraph,
			UnaryOperator<RunnableConfig> configure) {
		this(nodeId, parentCompileConfig, subGraph, configure, null, null);
	}

	public SubCompiledGraphNodeAction(String nodeId, CompileConfig parentCompileConfig, CompiledGraph subGraph) {
		this(nodeId, parentCompileConfig, subGraph, UnaryOperator.identity());
	}

	public String getResumeSubGraphId() {
		return resumeSubGraphId(nodeId);
	}

	@Override
	public ChildCheckpoint forkCheckpoint(CheckpointFork fork, RunnableConfig source, RunnableConfig target,
			ChildCheckpoint child, InterruptionMetadata pause) throws Exception {
		return subGraph.forkSubgraphCheckpoint(fork,
				configure.apply(childConfig(nodeId, source, parentCompileConfig, subGraph.compileConfig).build()),
				configure.apply(childConfig(nodeId, target, parentCompileConfig, subGraph.compileConfig).build()), child, pause);
	}

	/**
	 * Executes the given graph with the provided state and configuration.
	 * @param state The current state of the system, containing input data and
	 * intermediate results.
	 * @param config The configuration for the graph execution.
	 * @return A {@link CompletableFuture} that will complete with a result of type
	 * {@code Map<String, Object>}. If an exception occurs during execution, the future
	 * will be completed exceptionally.
	 */
	@Override
	public CompletableFuture<Map<String, Object>> apply(OverAllState state, RunnableConfig config) {
		try {
			var subGraphRunnableConfig = selectChildCheckpoint(nodeId, config, configure.apply(
					childConfig(nodeId, config, parentCompileConfig, subGraph.compileConfig).build()));
			boolean resume = shouldResume(nodeId, config);
			boolean useChildCheckpoint = config.metadata(getResumeSubGraphId())
				.filter(USE_CHILD_CHECKPOINT::equals).isPresent();
			if (resume && inputKeys == null && inputMapper == null && !useChildCheckpoint) {
				if (config.taskId().isEmpty()) {
					var edits = CheckpointStateValues.omitKeys(state.data(), subGraph.compileConfig.untrackedCheckpointKeys());
					subGraphRunnableConfig = subGraphRunnableConfig.checkPointId().isPresent()
							? subGraph.forkState(subGraphRunnableConfig, edits, null)
							: subGraph.updateState(subGraphRunnableConfig, edits);
				}
				return CompletableFuture.completedFuture(Map.of(outputKeyToParent(nodeId),
						subGraph.graphResponseStream(untrackedInputs(subGraph.compileConfig, state.data()), subGraphRunnableConfig)));
			}
			var inputs = state.data();
			if ((inputKeys != null || inputMapper != null) && (!resume || !subGraph.compileConfig.untrackedCheckpointKeys().isEmpty())) {
				inputs = inputMapper == null ? selectKeys(inputs, inputKeys)
						: CheckpointStateValues.copy(inputMapper.apply(state));
				String executionIdKey = GraphLifecycleListener.EXECUTION_ID_KEY;
				if (!resume && state.data().containsKey(executionIdKey)) {
					inputs.put(executionIdKey, state.data().get(executionIdKey));
				}
			}
			if (resume) {
				inputs = untrackedInputs(subGraph.compileConfig, inputs);
			}
			var liveInputs = CheckpointStateValues.withUntrackedKeys(inputs, subGraph.compileConfig.untrackedCheckpointKeys());
			var childState = OverAllStateBuilder.builder().withData(liveInputs).withStore(state.getStore())
					.withKeyStrategies(subGraph.getKeyStrategyMap())
					.withKeyStrategyRules(subGraph.getKeyStrategyRules()).build();
			var responses = subGraph.graphResponseStream(childState, subGraphRunnableConfig);
			if (outputKeys != null || outputMapper != null) {
				responses = responses.map(this::selectOutputs);
			}
			return CompletableFuture.completedFuture(Map.of(outputKeyToParent(nodeId), responses));
		}
		catch (Exception e) {
			return CompletableFuture.failedFuture(e);
		}
	}

	@SuppressWarnings("unchecked")
	private GraphResponse<NodeOutput> selectOutputs(GraphResponse<NodeOutput> response) {
		if (!response.isDone() || !(response.resultValue().orElse(null) instanceof Map<?, ?> state)) {
			return response;
		}
		var metadata = response.getAllMetadata();
		if (response.hasMetadata(GraphRunnerContext.BRANCH_WRITES)) {
			var writes = CheckpointWrite.decodeAll(response.getMetadata(GraphRunnerContext.BRANCH_WRITES)).stream()
				.map(this::projectOutput)
				.filter(write -> !write.isEmpty())
				.map(CheckpointWrite::encode)
				.toList();
			metadata.put(GraphRunnerContext.BRANCH_WRITES, writes);
		}
		return GraphResponse.done(projectOutput((Map<String, Object>) state), metadata);
	}

	private Map<String, Object> projectOutput(Map<String, Object> state) {
		return outputMapper == null ? selectKeys(state, outputKeys) : outputMapper.apply(CheckpointStateValues.copy(state));
	}

	private static Map<String, Object> selectKeys(Map<String, Object> state, Set<String> keys) {
		if (state instanceof CheckpointStateValues) {
			var selected = CheckpointStateValues.copy(state);
			selected.keySet().retainAll(keys);
			return selected;
		}
		var selected = new HashMap<String, Object>();
		for (String key : keys) {
			if (state.containsKey(key)) {
				selected.put(key, state.get(key));
			}
		}
		return selected;
	}
}
