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
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;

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
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Same shape as {@link ParallelBranchFailureMetricTest} but the failing branch fails while
 * its stream is converted into graph responses instead of while the node action runs. The
 * aggregation absorbs that error too, so the graph still succeeds and the failure has to
 * be accounted for on the node, not on the graph.
 */
class ParallelStreamBranchFailureMetricTest {

	private static final String NODE_METER = "spring.ai.alibaba.graph.node";

	private static final String NODE_NAME_TAG = "spring.ai.alibaba.graph.node.name";

	private static final String NODE_SUCCESS_TAG = "spring.ai.alibaba.graph.node.success";

	private static final String GRAPH_METER = "spring.ai.alibaba.graph";

	private static final String GRAPH_SUCCESS_TAG = "spring.ai.alibaba.graph.success";

	@Test
	void failedStreamIsRecordedOnTheNodeAndTheGraphStillSucceeds() throws Exception {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		ObservationRegistry registry = ObservationRegistry.create();
		registry.observationConfig()
			.observationHandler(new GraphNodeObservationHandler(meters))
			.observationHandler(new GraphObservationHandler(meters));

		var nodeErrors = new ConcurrentHashMap<String, Integer>();
		var failureReported = new CompletableFuture<Void>();
		GraphLifecycleListener recorder = new GraphLifecycleListener() {
			@Override
			public void onNodeError(String nodeId, Map<String, Object> state, Throwable ex, RunnableConfig config) {
				nodeErrors.merge(nodeId, 1, Integer::sum);
				failureReported.complete(null);
			}
		};

		// ANY_OF picks the first branch that completes, so the healthy branch has to wait
		// for the failing one; otherwise the scheduler may cancel badStream before its
		// error is accounted for and the assertions race.
		AsyncNodeActionWithConfig okStream = AsyncNodeActionWithConfig.node_async(
				(state, config) -> Map.of("messages", Mono.fromFuture(failureReported).thenMany(Flux.just("okStream"))));
		AsyncNodeActionWithConfig badStream = AsyncNodeActionWithConfig
			.node_async((state, config) -> Map.of("messages", Flux.error(new IllegalStateException("stream failed"))));
		AsyncNodeActionWithConfig merge = AsyncNodeActionWithConfig
			.node_async((state, config) -> Map.of("messages", "merge"));

		var workflow = new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("messages", new AppendStrategy());
			return strategies;
		})
			.addNode("okStream", okStream)
			.addNode("badStream", badStream)
			.addNode("merge", merge)
			.addEdge(START, "okStream")
			.addEdge(START, "badStream")
			.addEdge("okStream", "merge")
			.addEdge("badStream", "merge")
			.addEdge("merge", END);

		// Offering the recorder first makes it run after the observation listener (listeners
		// are dispatched last in first out), so the gate opens only once the failure has
		// been accounted for. Opening it earlier would let the graph finish and drop the
		// observation; the executor claims the terminal scene before the callbacks so a
		// cancellation during the notification cannot do the same.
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
			.blockLast(Duration.ofSeconds(5));

		assertNotNull(last, "the graph must produce output because ANY_OF absorbs the failed stream");
		assertEquals(1.0, nodeCounter(meters, "badStream", "false"),
				"the branch whose stream failed must be counted as a failure");
		assertEquals(0.0, nodeCounter(meters, "badStream", "true"),
				"the branch whose stream failed must not be counted as a success");
		assertEquals(1.0, graphCounter(meters, "true"),
				"the graph itself succeeds because ANY_OF absorbs the failed stream");
		assertEquals(0.0, graphCounter(meters, "false"),
				"the graph must not be counted as a failure when a single branch failed");
		assertEquals(1, nodeErrors.getOrDefault("badStream", 0),
				"a failed branch must be reported to a lifecycle listener once, not once per dispatch point");
		assertEquals(0, nodeErrors.getOrDefault("okStream", 0), "the branch that succeeded must not report a failure");
	}

	@Test
	void cancelledBranchIsCountedAsNeitherSuccessNorFailure() throws Exception {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		ObservationRegistry registry = ObservationRegistry.create();
		registry.observationConfig()
			.observationHandler(new GraphNodeObservationHandler(meters))
			.observationHandler(new GraphObservationHandler(meters));

		var slowSubscribed = new CompletableFuture<Void>();
		AsyncNodeActionWithConfig slowStream = AsyncNodeActionWithConfig.node_async((state, config) ->
				Map.of("messages", Flux.never().doOnSubscribe(subscription -> slowSubscribed.complete(null))));
		AsyncNodeActionWithConfig fastStream = AsyncNodeActionWithConfig.node_async(
				(state, config) -> Map.of("messages", Mono.fromFuture(slowSubscribed).thenMany(Flux.just("fastStream"))));
		AsyncNodeActionWithConfig merge = AsyncNodeActionWithConfig
			.node_async((state, config) -> Map.of("messages", "merge"));

		var workflow = new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("messages", new AppendStrategy());
			return strategies;
		})
			.addNode("slowStream", slowStream)
			.addNode("fastStream", fastStream)
			.addNode("merge", merge)
			.addEdge(START, "slowStream")
			.addEdge(START, "fastStream")
			.addEdge("slowStream", "merge")
			.addEdge("fastStream", "merge")
			.addEdge("merge", END);

		// Record which terminal scene each node is reported with. A cancelled branch used
		// to be reported through after(), the same callback a completed node uses, so a
		// listener could not tell the two apart.
		var terminalScenes = new CopyOnWriteArrayList<String>();
		// The aggregation cancels the branch it did not pick after the winner finished, so
		// the cancellation is dispatched from that branch's own thread and can land after
		// the graph has already produced its last output.
		var cancellationReported = new CountDownLatch(1);
		GraphLifecycleListener recorder = new GraphLifecycleListener() {
			@Override
			public void after(String nodeId, Map<String, Object> state, RunnableConfig config, Long curTime) {
				terminalScenes.add("after:" + nodeId);
			}

			@Override
			public void onNodeCancelled(String nodeId, Map<String, Object> state, RunnableConfig config) {
				terminalScenes.add("cancelled:" + nodeId);
				cancellationReported.countDown();
			}
		};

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
			.blockLast(Duration.ofSeconds(5));

		assertNotNull(last, "ANY_OF completes the graph once the fast branch finishes");
		assertEquals(1.0, nodeCounter(meters, "fastStream", "true"), "the branch that completed must be a success");
		assertEquals(0.0, nodeCounter(meters, "slowStream", "true"),
				"a branch cancelled by the aggregation never completed and must not be a success");
		assertEquals(0.0, nodeCounter(meters, "slowStream", "false"),
				"a cancelled branch did not fail either and must not be a failure");
		assertEquals(1.0, graphCounter(meters, "true"), "the graph itself succeeds");
		assertTrue(cancellationReported.await(5, TimeUnit.SECONDS),
				"the cancelled branch must be reported as cancelled, got " + terminalScenes);
		assertTrue(terminalScenes.contains("cancelled:slowStream"),
				"the cancelled branch must be reported as cancelled, got " + terminalScenes);
		assertFalse(terminalScenes.contains("after:slowStream"),
				"a cancelled branch must not be reported as a completed node, got " + terminalScenes);
		assertFalse(terminalScenes.contains("cancelled:fastStream"),
				"the branch that completed must not be reported as cancelled, got " + terminalScenes);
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
