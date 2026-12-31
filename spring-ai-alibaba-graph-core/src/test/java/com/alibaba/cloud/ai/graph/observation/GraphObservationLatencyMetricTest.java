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

import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.alibaba.cloud.ai.graph.observation.edge.GraphEdgeObservationContext;
import com.alibaba.cloud.ai.graph.observation.edge.GraphEdgeObservationHandler;
import com.alibaba.cloud.ai.graph.observation.graph.GraphObservationContext;
import com.alibaba.cloud.ai.graph.observation.graph.GraphObservationHandler;
import com.alibaba.cloud.ai.graph.observation.node.GraphNodeObservationContext;
import com.alibaba.cloud.ai.graph.observation.node.GraphNodeObservationHandler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the graph observation handlers expose the time spent in a node, graph or
 * edge, not only how often it ran.
 *
 * The existing metrics are counters named {@code spring.ai.alibaba.graph},
 * {@code spring.ai.alibaba.graph.node} and {@code spring.ai.alibaba.graph.edge}; they
 * answer "how many times" but not "how long". Without a timing meter a slow node cannot
 * be told apart from a fast one without opening individual traces.
 */
class GraphObservationLatencyMetricTest {

	private static final long OBSERVED_MILLIS = 20L;

	@Test
	void nodeObservationRecordsExecutionLatency() {
		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		GraphNodeObservationHandler handler = new GraphNodeObservationHandler(registry);
		GraphNodeObservationContext context = new GraphNodeObservationContext("fetch", "node");

		handler.onStart(context);
		sleep(OBSERVED_MILLIS);
		handler.onStop(context);

		Timer timer = registry.find("spring.ai.alibaba.graph.node.duration").timer();
		assertNotNull(timer, "a completed node observation must record a timing meter");
		assertEquals(1, timer.count(), "one completed node must contribute one timing sample");
		assertTrue(timer.totalTime(TimeUnit.MILLISECONDS) >= OBSERVED_MILLIS / 2,
				"the recorded time must cover the observed execution");
	}

	@Test
	void graphAndEdgeObservationsRecordExecutionLatency() {
		SimpleMeterRegistry registry = new SimpleMeterRegistry();

		GraphObservationHandler graphHandler = new GraphObservationHandler(registry);
		GraphObservationContext graphContext = new GraphObservationContext("graph", Map.of(), Map.of());
		graphHandler.onStart(graphContext);
		sleep(OBSERVED_MILLIS);
		graphHandler.onStop(graphContext);

		GraphEdgeObservationHandler edgeHandler = new GraphEdgeObservationHandler(registry);
		GraphEdgeObservationContext edgeContext = new GraphEdgeObservationContext("from->to", Map.of(), "to");
		edgeHandler.onStart(edgeContext);
		sleep(OBSERVED_MILLIS);
		edgeHandler.onStop(edgeContext);

		Timer graphTimer = registry.find("spring.ai.alibaba.graph.duration").timer();
		Timer edgeTimer = registry.find("spring.ai.alibaba.graph.edge.duration").timer();
		assertNotNull(graphTimer, "a completed graph observation must record a timing meter");
		assertNotNull(edgeTimer, "a completed edge observation must record a timing meter");
		assertTrue(graphTimer.totalTime(TimeUnit.MILLISECONDS) >= OBSERVED_MILLIS / 2);
		assertTrue(edgeTimer.totalTime(TimeUnit.MILLISECONDS) >= OBSERVED_MILLIS / 2);
	}

	@Test
	void countingBehaviourIsKept() {
		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		GraphNodeObservationHandler handler = new GraphNodeObservationHandler(registry);

		handler.onStart(new GraphNodeObservationContext("fetch", "node"));
		handler.onStop(new GraphNodeObservationContext("fetch", "node"));

		Counter counter = registry.find("spring.ai.alibaba.graph.node").counter();
		assertNotNull(counter, "the existing execution counter must not be replaced by the timing meter");
		assertEquals(1.0, counter.count());
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
