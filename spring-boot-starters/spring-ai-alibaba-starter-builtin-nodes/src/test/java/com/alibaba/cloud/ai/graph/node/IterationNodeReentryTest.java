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
package com.alibaba.cloud.ai.graph.node;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;

class IterationNodeReentryTest {

	@ParameterizedTest
	@CsvSource({ "[3], [6]", "[], []" })
	void newBatchReplacesThePreviousResultOnTheSameThread(String input, String expected) throws Exception {
		var graph = iteration().compile(CompileConfig.builder().saverConfig(saver()).build());
		var thread = RunnableConfig.builder().threadId("batches").build();

		var first = graph.invoke(Map.of("batch", "[1,2]"), thread).orElseThrow();
		assertEquals("[2,4]", first.value("result").orElseThrow());

		var second = graph.invoke(Map.of("batch", input), thread).orElseThrow();
		assertEquals(expected, second.value("result").orElseThrow());
	}

	@Test
	void anOuterLoopCanReenterAnAppendedIterationWithoutASaver() throws Exception {
		var flow = body().addNode("reload", node_async(state -> Map.of("batch", List.of(3), "reloaded", true)));
		converter().tempArrayKey("items")
			.tempIndexKey("pending")
			.tempStartFlagKey("started")
			.tempEndFlagKey("more")
			.subGraphStartNodeName("double")
			.subGraphEndNodeName("double")
			.appendToStateGraph(flow, "loop", "out");

		var graph = flow.addEdge(START, "loop")
			.addEdge("reload", "loop")
			.addConditionalEdges("out", edge_async(state -> state.value("reloaded", false) ? "done" : "again"),
					Map.of("done", END, "again", "reload"))
			.compile();

		var result = graph.invoke(Map.of("batch", List.of(1, 2))).orElseThrow();
		assertEquals("[6]", result.value("result").orElseThrow());
	}

	@Test
	void resumingAnUnfinishedBatchRetainsItsPartialResult() throws Exception {
		var graph = iteration().compile(CompileConfig.builder().interruptAfter("iteration_end").saverConfig(saver()).build());
		var thread = RunnableConfig.builder().threadId("resume").build();

		graph.invokeAndGetResponse(Map.of("batch", "[1,2]"), thread);
		assertEquals("[2]", graph.getState(thread).state().value("result").orElseThrow());

		graph.invokeAndGetResponse(Map.of(), thread.withResume());
		assertEquals("[2,4]", graph.getState(thread).state().value("result").orElseThrow());
	}

	private static SaverConfig saver() {
		return SaverConfig.builder().register(new MemorySaver()).build();
	}

	private static StateGraph body() throws Exception {
		return new StateGraph().addNode("double",
				node_async(state -> Map.of("doubled", 2 * state.value("item", Integer.class).orElseThrow())));
	}

	private static IterationNode.Converter<Integer, Integer> converter() {
		return IterationNode.<Integer, Integer>converter()
			.inputArrayJsonKey("batch")
			.outputArrayJsonKey("result")
			.iteratorItemKey("item")
			.iteratorResultKey("doubled");
	}

	private static StateGraph iteration() throws Exception {
		return converter().subGraph(body().addEdge(START, "double").addEdge("double", END)).convertToStateGraph();
	}

}
