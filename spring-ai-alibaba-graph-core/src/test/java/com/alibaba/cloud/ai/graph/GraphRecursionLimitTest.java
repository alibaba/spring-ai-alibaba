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

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphRecursionLimitTest {

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void truncatedRunFailsAndCanResume(boolean releaseThread) throws Exception {
		var finish = new AtomicBoolean();
		var calls = new AtomicInteger();
		var graph = new StateGraph(() -> Map.of("count", KeyStrategy.REPLACE))
			.addNode("work", node_async(state -> Map.of("count", calls.incrementAndGet())))
			.addEdge(START, "work")
			.addConditionalEdges("work", edge_async(state -> finish.get() ? "done" : "again"),
					Map.of("done", END, "again", "work"))
			.compile(CompileConfig.builder().recursionLimit(5).releaseThread(releaseThread).build());
		var config = RunnableConfig.builder().threadId("truncated").build();

		var error = assertThrows(IllegalStateException.class, () -> graph.invoke(Map.of(), config));
		assertTrue(error.getMessage().contains("recursion limit"));
		assertEquals(4, calls.get());
		assertEquals("work", graph.getState(config).next());
		assertEquals(4, graph.getState(config).state().value("count").orElseThrow());

		finish.set(true);
		var result = graph.invoke(Map.of(), config.withResume()).orElseThrow();
		assertEquals(5, result.value("count").orElseThrow());
		assertEquals(releaseThread, graph.getStateHistory(config).isEmpty());
	}

	@Test
	void reachingEndOnLastAllowedStepStillCompletesAndReleases() throws Exception {
		var graph = new StateGraph()
			.addNode("work", node_async(state -> Map.of("done", true)))
			.addEdge(START, "work")
			.addEdge("work", END)
			.compile(CompileConfig.builder().recursionLimit(2).releaseThread(true).build());
		var config = RunnableConfig.builder().threadId("complete").build();

		assertEquals(true, graph.invoke(Map.of(), config).orElseThrow().value("done").orElseThrow());
		assertTrue(graph.getStateHistory(config).isEmpty());
	}

}
