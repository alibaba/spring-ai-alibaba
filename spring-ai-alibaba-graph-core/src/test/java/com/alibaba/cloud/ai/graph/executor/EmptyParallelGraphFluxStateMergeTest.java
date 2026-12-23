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
package com.alibaba.cloud.ai.graph.executor;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.InterruptableAction;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.streaming.ParallelGraphFlux;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Verifies that ordinary state values survive a node returning an empty ParallelGraphFlux.
 */
public class EmptyParallelGraphFluxStateMergeTest {

	@Test
	void testEmptyParallelGraphFluxMergesStateBeforeNextNode() throws Exception {
		CompiledGraph graph = buildGraph();

		OverAllState finalState = graph.invoke(Map.of()).orElseThrow();

		assertEquals("ok", finalState.value("seen", ""));
	}

	@Test
	void testEmptyParallelGraphFluxStillRunsInterruptAfterHook() throws Exception {
		CompiledGraph graph = buildGraphWithInterruptingFanout();

		AtomicReference<NodeOutput> lastOutput = new AtomicReference<>();
		List<String> nodes = graph.stream(Map.of()).doOnNext(lastOutput::set).map(NodeOutput::node).collectList().block();

		assertEquals("fanout", nodes.get(nodes.size() - 1));
		assertInstanceOf(InterruptionMetadata.class, lastOutput.get());
	}

	private static CompiledGraph buildGraphWithInterruptingFanout() throws Exception {
		StateGraph stateGraph = new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("streams", new ReplaceStrategy());
			strategies.put("value", new ReplaceStrategy());
			strategies.put("seen", new ReplaceStrategy());
			return strategies;
		}).addNode("fanout", new InterruptingEmptyFluxFanout())
			.addNode("join", node_async(state -> Map.of(
					"seen", state.value("value", ""))))
			.addEdge(START, "fanout")
			.addEdge("fanout", "join")
			.addEdge("join", END);
		return stateGraph.compile();
	}

	private static final class InterruptingEmptyFluxFanout implements AsyncNodeActionWithConfig, InterruptableAction {

		@Override
		public CompletableFuture<Map<String, Object>> apply(OverAllState state, RunnableConfig config) {
			return CompletableFuture.completedFuture(Map.of(
					"streams", ParallelGraphFlux.empty(),
					"value", "ok"));
		}

		@Override
		public Optional<InterruptionMetadata> interrupt(String nodeId, OverAllState state, RunnableConfig config) {
			return Optional.empty();
		}

		@Override
		public Optional<InterruptionMetadata> interruptAfter(String nodeId, OverAllState state,
				Map<String, Object> actionResult, RunnableConfig config) {
			if (!"ok".equals(actionResult.get("value"))) {
				return Optional.empty();
			}
			return Optional.of(InterruptionMetadata.builder(nodeId, state).build());
		}
	}

	private static CompiledGraph buildGraph() throws Exception {
		StateGraph stateGraph = new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("streams", new ReplaceStrategy());
			strategies.put("value", new ReplaceStrategy());
			strategies.put("seen", new ReplaceStrategy());
			return strategies;
		}).addNode("fanout", node_async(state -> Map.of(
				"streams", ParallelGraphFlux.empty(),
				"value", "ok")))
			.addNode("join", node_async(state -> Map.of(
					"seen", state.value("value", ""))))
			.addEdge(START, "fanout")
			.addEdge("fanout", "join")
			.addEdge("join", END);
		return stateGraph.compile();
	}

}
