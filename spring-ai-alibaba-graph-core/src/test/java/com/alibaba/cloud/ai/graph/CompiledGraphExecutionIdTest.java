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

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The entry points that accept a caller-built {@link OverAllState} bypass
 * {@code stateCreate(Map)}, so a state without an execution identity used to run with an
 * empty identity. Run-scoped features that key their counters by execution identity (for
 * example {@code ModelCallLimitHook} and {@code ToolCallLimitHook}) then treated every
 * such invocation as the same run.
 */
class CompiledGraphExecutionIdTest {

	private static final String NODE = "worker";

	private static CompiledGraph singleNodeGraph() throws Exception {
		StateGraph graph = new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("value", KeyStrategy.REPLACE);
			return strategies;
		}).addNode(NODE, node_async(state -> Map.of("value", "done")))
			.addEdge(START, NODE)
			.addEdge(NODE, END);
		return graph.compile();
	}

	private static String executionId(OverAllState state) {
		return state.<String>value(GraphLifecycleListener.EXECUTION_ID_KEY).orElse("");
	}

	@Test
	void invokeWithCallerStateAllocatesAExecutionIdPerRun() throws Exception {
		CompiledGraph graph = singleNodeGraph();
		RunnableConfig config = RunnableConfig.builder().threadId("thread").build();

		OverAllState first = new OverAllState();
		graph.invoke(first, config).orElseThrow();
		OverAllState second = new OverAllState();
		graph.invoke(second, config).orElseThrow();

		assertTrue(executionId(first).length() > 0, "caller-supplied state must run with an execution id");
		assertTrue(executionId(second).length() > 0, "caller-supplied state must run with an execution id");
		assertNotEquals(executionId(first), executionId(second), "each run must get its own identity");
	}

	@Test
	void graphResponseStreamWithCallerStateAllocatesAExecutionIdPerRun() throws Exception {
		CompiledGraph graph = singleNodeGraph();
		RunnableConfig config = RunnableConfig.builder().threadId("thread").build();

		OverAllState first = new OverAllState();
		graph.graphResponseStream(first, config).blockLast();
		OverAllState second = new OverAllState();
		graph.graphResponseStream(second, config).blockLast();

		assertTrue(executionId(first).length() > 0, "caller-supplied state must run with an execution id");
		assertNotEquals(executionId(first), executionId(second), "each run must get its own identity");
	}

	@Test
	void restoredExecutionIdIsKept() throws Exception {
		CompiledGraph graph = singleNodeGraph();
		RunnableConfig config = RunnableConfig.builder().threadId("thread").build();

		OverAllState resumed = new OverAllState(Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "resumed-run"));
		graph.invoke(resumed, config).orElseThrow();

		assertEquals("resumed-run", executionId(resumed), "a resumed state keeps the identity of its run");
	}

}
