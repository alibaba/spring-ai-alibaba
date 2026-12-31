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
package com.alibaba.cloud.ai.graph.observation;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncMultiCommandAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.MultiCommand;
import com.alibaba.cloud.ai.graph.action.Send;
import com.alibaba.cloud.ai.graph.observation.graph.GraphObservationHandler;
import com.alibaba.cloud.ai.graph.observation.node.GraphNodeObservationHandler;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * One node can be dispatched more than once in a single step, for example when a
 * {@code MultiCommand} sends two inputs to the same worker. Each invocation is a separate
 * execution and has to be counted separately.
 */
class RepeatedNodeDispatchMetricTest {

	private static final String NODE_METER = "spring.ai.alibaba.graph.node";

	private static final String NODE_NAME_TAG = "spring.ai.alibaba.graph.node.name";

	private static final String NODE_SUCCESS_TAG = "spring.ai.alibaba.graph.node.success";

	@Test
	void everyDispatchOfTheSameNodeIsCounted() throws Exception {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		ObservationRegistry registry = ObservationRegistry.create();
		registry.observationConfig()
			.observationHandler(new GraphNodeObservationHandler(meters))
			.observationHandler(new GraphObservationHandler(meters));

		AsyncMultiCommandAction route = AsyncMultiCommandAction.node_async((state, config) -> MultiCommand.dispatch(
				List.of(new Send("worker", Map.of("item", "left")), new Send("worker", Map.of("item", "right"))),
				Map.of("routeValue", "shared")));

		var workflow = new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("results", new AppendStrategy());
			return strategies;
		})
			.addNode("route", route, Map.of("worker", "worker"))
			.addNode("worker", (AsyncNodeActionWithConfig) (state, config) -> java.util.concurrent.CompletableFuture
				.completedFuture(Map.of("results", List.of(config.taskId().orElseThrow()))))
			.addEdge(START, "route")
			.addEdge("worker", END);

		var app = workflow
			.compile(CompileConfig.builder().withLifecycleListener(new GraphObservationLifecycleListener(registry)).build());

		var events = app.graphResponseStream(Map.of("item", "parent"), RunnableConfig.builder().build())
			.collectList()
			.block(Duration.ofSeconds(5));

		assertNotNull(events, "the graph must produce a response stream");
		assertEquals(2.0, nodeCounter(meters, "worker", "true"),
				"both dispatches of the same node must be counted as successes");
	}

	private static double nodeCounter(SimpleMeterRegistry meters, String node, String success) {
		Counter counter = meters.find(NODE_METER).tag(NODE_NAME_TAG, node).tag(NODE_SUCCESS_TAG, success).counter();
		return counter == null ? 0.0 : counter.count();
	}

}
