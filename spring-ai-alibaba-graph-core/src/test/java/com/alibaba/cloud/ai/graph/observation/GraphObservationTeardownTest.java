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
import java.util.concurrent.atomic.AtomicInteger;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.observation.graph.GraphObservationHandler;
import com.alibaba.cloud.ai.graph.observation.node.GraphNodeObservationHandler;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.streaming.GraphFlux;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The last word about a node can arrive after the graph ended: an ANY_OF aggregation picks
 * a sibling as soon as it finishes, so the graph reaches END while the failed branch is
 * still being reported to the listeners. The teardown must keep the per node bookkeeping
 * alive until those notifications have run, otherwise the failure is dropped and the node
 * meters report a node that neither succeeded nor failed.
 */
class GraphObservationTeardownTest {

	private static final String NODE_METER = "spring.ai.alibaba.graph.node";

	private static final String NODE_NAME_TAG = "spring.ai.alibaba.graph.node.name";

	private static final String NODE_SUCCESS_TAG = "spring.ai.alibaba.graph.node.success";

	private static final String NODE_DURATION_METER = "spring.ai.alibaba.graph.node.duration";

	private static final String GRAPH_METER = "spring.ai.alibaba.graph";

	private static final String GRAPH_SUCCESS_TAG = "spring.ai.alibaba.graph.success";

	@Test
	void failureNotifiedAfterTheGraphEndedIsStillCounted() {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		ObservationRegistry registry = ObservationRegistry.create();
		registry.observationConfig()
			.observationHandler(new GraphNodeObservationHandler(meters))
			.observationHandler(new GraphObservationHandler(meters));

		GraphObservationLifecycleListener listener = new GraphObservationLifecycleListener(registry);
		Map<String, Object> state = new HashMap<>();
		state.put(GraphLifecycleListener.EXECUTION_ID_KEY, "execution-1");
		RunnableConfig config = RunnableConfig.builder()
			.addMetadata(RunnableConfig.TASK_ID_METADATA_KEY, "branch-task")
			.build();

		listener.onStart(StateGraph.START, state, null);
		listener.before("nodeA", state, config, System.currentTimeMillis());
		// The aggregation picked the sibling, so the graph ends before the failed branch is
		// reported: this is the ordering that must not lose the failure.
		listener.onComplete(StateGraph.END, state, null);
		listener.onNodeError("nodeA", state, new IllegalStateException("branch failed"), config);

		assertEquals(1.0, counterCount(meters, NODE_METER, NODE_SUCCESS_TAG, "false"),
				"a failure notified after the graph ended must still be counted");
		assertEquals(0.0, counterCount(meters, NODE_METER, NODE_SUCCESS_TAG, "true"),
				"the failed node must not be counted as a success");
		assertEquals(1, timerCount(meters, NODE_DURATION_METER, NODE_SUCCESS_TAG, "false"),
				"the failed node must still record its latency sample");
		assertEquals(1.0, counterCount(meters, GRAPH_METER, GRAPH_SUCCESS_TAG, "true"),
				"the graph itself succeeded because the aggregation absorbed the failed branch");

		// The bookkeeping is dropped once the pending notification ran, so a repeated
		// notification cannot count the same failure twice.
		listener.onNodeError("nodeA", state, new IllegalStateException("branch failed"), config);
		assertEquals(1.0, counterCount(meters, NODE_METER, NODE_SUCCESS_TAG, "false"),
				"the same failure must not be counted twice");
	}

	@Test
	void streamChildFailureLeavesNoRetainedExecution() throws Exception {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		ObservationRegistry registry = ObservationRegistry.create();
		registry.observationConfig()
			.observationHandler(new GraphNodeObservationHandler(meters))
			.observationHandler(new GraphObservationHandler(meters));

		// The node and its stream carry different ids: the observation is opened for
		// parent, the error is reported for child. Nothing may be left behind once the graph
		// failed.
		StateGraph workflow = new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("stream", new AppendStrategy());
			return strategies;
		}).addEdge(START, "parent")
			.addNode("parent", node_async(state -> Map.of("stream",
					GraphFlux.of("child", Flux.error(new IllegalStateException("child failed"))))))
			.addEdge("parent", END);

		var app = workflow.compile(CompileConfig.builder()
			.withLifecycleListener(new GraphObservationLifecycleListener(registry))
			.build());

		int retainedBefore = GraphObservationLifecycleListener.trackedExecutions();
		RuntimeException error = assertThrows(RuntimeException.class,
				() -> app.stream(Map.of(), RunnableConfig.builder().threadId("thread-1").build()).blockLast());
		assertEquals("child failed", error.getMessage());
		assertEquals(retainedBefore, GraphObservationLifecycleListener.trackedExecutions(),
				"a graph that failed must not leave its observation behind");
		assertEquals(1.0, counterCount(meters, NODE_METER, NODE_SUCCESS_TAG, "false"),
				"the node whose stream failed must be counted as a failure");
		assertEquals(0.0, counterCount(meters, NODE_METER, NODE_SUCCESS_TAG, "true"),
				"the node whose stream failed must not be counted as a success");
	}

	@Test
	void finishedExecutionsThatOweANotificationAreBounded() {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		ObservationRegistry registry = ObservationRegistry.create();
		registry.observationConfig()
			.observationHandler(new GraphNodeObservationHandler(meters))
			.observationHandler(new GraphObservationHandler(meters));

		ScopeRecorder scopes = new ScopeRecorder();
		registry.observationConfig().observationHandler(scopes);

		GraphObservationLifecycleListener listener = new GraphObservationLifecycleListener(registry);
		int retainedBefore = GraphObservationLifecycleListener.trackedExecutions();
		int executions = 40;
		for (int i = 0; i < executions; i++) {
			Map<String, Object> state = Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "execution-" + i);
			listener.onStart(START, state, null);
			listener.before("nodeA", state, null, System.currentTimeMillis());
			// The graph ends while the node is still unreported, which is the shape a late
			// notification needs the context for.
			listener.onComplete(END, state, null);
		}

		assertTrue(GraphObservationLifecycleListener.trackedExecutions() - retainedBefore <= 32,
				"finished executions waiting for a notification must not accumulate: "
						+ GraphObservationLifecycleListener.trackedExecutions());

		// Report the nodes that are still retained, so the cases in this class do not share
		// that state.
		for (int i = 0; i < executions; i++) {
			listener.onNodeError("nodeA", Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "execution-" + i),
					new IllegalStateException("reported late"), null);
		}
		assertEquals(retainedBefore, GraphObservationLifecycleListener.trackedExecutions(),
				"a late notification must release the execution it was waiting for");
		assertEquals(scopes.opened.get(), scopes.closed.get(),
				"an execution dropped by the bound must not leave an open scope behind");
	}

	@Test
	void evictingAFinishedExecutionDoesNotDropAnActiveOneWithTheSameId() {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		ObservationRegistry registry = ObservationRegistry.create();
		registry.observationConfig()
			.observationHandler(new GraphNodeObservationHandler(meters))
			.observationHandler(new GraphObservationHandler(meters));

		GraphObservationLifecycleListener listener = new GraphObservationLifecycleListener(registry);
		Map<String, Object> reusedState = Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "reused-execution");

		// The first execution ends with a node still unreported, so its context waits in the
		// finished queue under the reused id.
		listener.onStart(START, reusedState, null);
		listener.before("nodeA", reusedState, null, System.currentTimeMillis());
		listener.onComplete(END, reusedState, null);

		// A later run carries the same execution id and replaces the context.
		listener.onStart(START, reusedState, null);

		// Drive enough other finished executions through the queue to evict the stale entry.
		for (int i = 0; i < 40; i++) {
			Map<String, Object> state = Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "filler-" + i);
			listener.onStart(START, state, null);
			listener.before("nodeA", state, null, System.currentTimeMillis());
			listener.onComplete(END, state, null);
		}

		// The active context survived the eviction, so the node and the graph of the
		// reused id are still observed.
		double graphsBefore = counterCount(meters, GRAPH_METER, GRAPH_SUCCESS_TAG, "true");
		listener.before("nodeB", reusedState, null, System.currentTimeMillis());
		listener.after("nodeB", reusedState, null, System.currentTimeMillis());
		listener.onComplete(END, reusedState, null);

		Counter nodeB = meters.find(NODE_METER).tag(NODE_NAME_TAG, "nodeB").tag(NODE_SUCCESS_TAG, "true").counter();
		assertEquals(1.0, nodeB == null ? 0.0 : nodeB.count(),
				"the active execution sharing the evicted id must keep recording its nodes");
		assertEquals(graphsBefore + 1, counterCount(meters, GRAPH_METER, GRAPH_SUCCESS_TAG, "true"),
				"the active execution sharing the evicted id must still finish its graph observation");

		// Report the nodes the filler executions still owe so their contexts are released.
		for (int i = 0; i < 40; i++) {
			listener.onNodeError("nodeA", Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "filler-" + i),
					new IllegalStateException("reported late"), null);
		}
	}

	/** Counts the scopes the listener opens and closes, which the registry reports to handlers. */
	private static final class ScopeRecorder implements ObservationHandler<Observation.Context> {

		private final AtomicInteger opened = new AtomicInteger();

		private final AtomicInteger closed = new AtomicInteger();

		@Override
		public void onScopeOpened(Observation.Context context) {
			this.opened.incrementAndGet();
		}

		@Override
		public void onScopeClosed(Observation.Context context) {
			this.closed.incrementAndGet();
		}

		@Override
		public boolean supportsContext(Observation.Context context) {
			return true;
		}

	}

	private static double counterCount(SimpleMeterRegistry meters, String name, String tagKey, String tagValue) {
		Counter counter = meters.find(name).tag(tagKey, tagValue).counter();
		return counter == null ? 0.0 : counter.count();
	}

	private static long timerCount(SimpleMeterRegistry meters, String name, String tagKey, String tagValue) {
		Timer timer = meters.find(name).tag(tagKey, tagValue).timer();
		return timer == null ? 0L : timer.count();
	}

}
