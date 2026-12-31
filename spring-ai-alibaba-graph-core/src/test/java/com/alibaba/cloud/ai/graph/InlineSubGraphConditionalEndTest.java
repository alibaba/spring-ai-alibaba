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
package com.alibaba.cloud.ai.graph;

import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An inline subgraph whose conditional edge routes to END leaves through the subgraph
 * node's own exit edge, also when that exit edge is conditional.
 */
class InlineSubGraphConditionalEndTest {

	private static final String SUB_WORK = SubGraphNode.formatId("sub", "work");

	private static final String SUB_EXIT = SubGraphNode.formatId("sub", END);

	@Test
	void childConditionalEndFollowsParentConditionalExit() throws Exception {
		var graph = parent(child(1), edge -> edge.addConditionalEdges("sub", edge_async(state -> "next"),
				Map.of("next", "after", "stop", END)));

		assertEquals(List.of(START, SUB_WORK, SUB_EXIT, "after", END), run(graph));
	}

	@Test
	void childLoopsUntilItsConditionThenFollowsParentConditionalExit() throws Exception {
		var graph = parent(child(3), edge -> edge.addConditionalEdges("sub", edge_async(state -> "next"),
				Map.of("next", "after", "stop", END)));

		assertEquals(List.of(START, SUB_WORK, SUB_WORK, SUB_WORK, SUB_EXIT, "after", END), run(graph));
	}

	@Test
	void parentConditionalExitCanStillEndTheRun() throws Exception {
		var graph = parent(child(1), edge -> edge.addConditionalEdges("sub", edge_async(state -> "stop"),
				Map.of("next", "after", "stop", END)));

		assertEquals(List.of(START, SUB_WORK, SUB_EXIT, END), run(graph));
	}

	@Test
	void directParentExitNeedsNoExitNode() throws Exception {
		var graph = parent(child(1), edge -> edge.addEdge("sub", "after"));

		assertEquals(List.of(START, SUB_WORK, "after", END), run(graph));
	}

	@Test
	void directChildEndNeedsNoExitNode() throws Exception {
		var child = new StateGraph().addNode("work", node_async(state -> Map.of("visits", "work")))
			.addEdge(START, "work")
			.addEdge("work", END);
		var graph = parent(child, edge -> edge.addConditionalEdges("sub", edge_async(state -> "next"),
				Map.of("next", "after", "stop", END)));

		assertEquals(List.of(START, SUB_WORK, "after", END), run(graph));
	}

	@Test
	void parentNodeWithTheExitNodeIdIsRejected() throws Exception {
		var graph = new StateGraph(() -> Map.of("visits", new AppendStrategy())).addNode("sub", child(1))
			.addNode(SUB_EXIT, node_async(state -> Map.of("visits", SUB_EXIT)))
			.addEdge(START, "sub")
			.addConditionalEdges("sub", edge_async(state -> "next"), Map.of("next", SUB_EXIT, "stop", END))
			.addEdge(SUB_EXIT, END);

		var error = assertThrows(GraphStateException.class, graph::compile);
		assertTrue(error.getMessage().contains(SUB_EXIT), error.getMessage());
	}

	/** A child that runs {@code work} {@code times} times, then routes to END. */
	private static StateGraph child(int times) throws Exception {
		return new StateGraph().addNode("work", node_async(state -> Map.of("visits", "work")))
			.addEdge(START, "work")
			.addConditionalEdges("work",
					edge_async(state -> state.value("visits", List.class).orElse(List.of()).size() < times ? "again"
							: END),
					Map.of("again", "work", END, END));
	}

	private interface ExitEdge {

		StateGraph add(StateGraph graph) throws Exception;

	}

	private static CompiledGraph parent(StateGraph child, ExitEdge exitEdge) throws Exception {
		var graph = new StateGraph(() -> Map.of("visits", new AppendStrategy())).addNode("sub", child)
			.addNode("after", node_async(state -> Map.of("visits", "after")))
			.addEdge(START, "sub")
			.addEdge("after", END);
		return exitEdge.add(graph).compile();
	}

	private static List<String> run(CompiledGraph graph) {
		return graph.stream(Map.of()).map(NodeOutput::node).collectList().block();
	}

}
