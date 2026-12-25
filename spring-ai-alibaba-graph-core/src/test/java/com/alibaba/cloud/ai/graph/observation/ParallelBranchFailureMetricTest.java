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

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.NodeAggregationStrategy;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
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
 * A branch that fails inside an ANY_OF parallel step is absorbed by the aggregation, so
 * the graph itself still succeeds. The node that failed must nevertheless be recorded as
 * a failure, otherwise the success ratio of the node meters is wrong.
 */
class ParallelBranchFailureMetricTest {

	private static final String NODE_METER = "spring.ai.alibaba.graph.node";

	private static final String NODE_NAME_TAG = "spring.ai.alibaba.graph.node.name";

	private static final String NODE_SUCCESS_TAG = "spring.ai.alibaba.graph.node.success";

	private static final String GRAPH_METER = "spring.ai.alibaba.graph";

	private static final String GRAPH_SUCCESS_TAG = "spring.ai.alibaba.graph.success";

	@Test
	void failedBranchIsRecordedAsFailureWhileTheGraphSucceeds() throws Exception {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		ObservationRegistry registry = ObservationRegistry.create();
		registry.observationConfig()
			.observationHandler(new GraphNodeObservationHandler(meters))
			.observationHandler(new GraphObservationHandler(meters));

		// The healthy branch has to stay unfinished until the failing branch has been
		// reported, and it must not do that by occupying a worker: with a single worker
		// the failed branch would never run and ANY_OF would cancel it first.
		var failureReported = new CompletableFuture<Void>();
		AsyncNodeActionWithConfig okBranch = (state, config) -> failureReported
			.thenApply(ignored -> Map.<String, Object>of("messages", "okBranch"));
		AsyncNodeActionWithConfig badBranch = AsyncNodeActionWithConfig.node_async((state, config) -> {
			throw new IllegalStateException("branch failed");
		});
		AsyncNodeActionWithConfig merge = AsyncNodeActionWithConfig
			.node_async((state, config) -> Map.of("messages", "merge"));

		// Releases the healthy branch from inside the failure callback, which is the worst
		// case for the aggregation: the winner is ready while the failed branch is still
		// being accounted for.
		GraphLifecycleListener recorder = new GraphLifecycleListener() {
			@Override
			public void onNodeError(String nodeId, Map<String, Object> state, Throwable ex, RunnableConfig config) {
				failureReported.complete(null);
			}
		};

		var workflow = new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("messages", new AppendStrategy());
			return strategies;
		})
			.addNode("okBranch", okBranch)
			.addNode("badBranch", badBranch)
			.addNode("merge", merge)
			.addEdge(START, "okBranch")
			.addEdge(START, "badBranch")
			.addEdge("okBranch", "merge")
			.addEdge("badBranch", "merge")
			.addEdge("merge", END);

		// Listeners are dispatched last in first out, so the recorder is offered first to
		// run after the observation listener. That ordering belongs to this test: releasing
		// the healthy branch earlier would let the graph finish and drop the observation
		// that the failure is recorded on. Whether a cancellation arriving during the
		// notification may swallow the failure is a production concern, and the executor
		// answers it by claiming the terminal scene before the callbacks run.
		var app = workflow
			.compile(CompileConfig.builder()
				.withLifecycleListener(recorder)
				.withLifecycleListener(new GraphObservationLifecycleListener(registry))
				.build());

		NodeOutput last = app
			.stream(Map.of(),
					RunnableConfig.builder()
						.addParallelNodeAggregationStrategy("merge", NodeAggregationStrategy.ANY_OF)
						.addParallelNodeExecutor(START, ForkJoinPool.commonPool())
						.build())
			.blockLast();

		assertNotNull(last, "the graph must produce output because ANY_OF absorbs the failed branch");
		assertEquals(1.0, nodeCounter(meters, "badBranch", "false"),
				"the failed branch must be counted as a failure");
		assertEquals(0.0, nodeCounter(meters, "badBranch", "true"),
				"the failed branch must not be counted as a success");
		assertEquals(1.0, nodeCounter(meters, "okBranch", "true"),
				"the branch that succeeded must be counted as a success");
		assertEquals(1.0, graphCounter(meters, "true"),
				"the graph itself succeeds because ANY_OF absorbs the failed branch");
	}

	private static double nodeCounter(SimpleMeterRegistry meters, String node, String success) {
		Counter counter = meters.find(NODE_METER).tag(NODE_NAME_TAG, node).tag(NODE_SUCCESS_TAG, success).counter();
		return counter == null ? 0.0 : counter.count();
	}

	private static double graphCounter(SimpleMeterRegistry meters, String success) {
		Counter counter = meters.find(GRAPH_METER).tag(GRAPH_SUCCESS_TAG, success).counter();
		return counter == null ? 0.0 : counter.count();
	}

}
