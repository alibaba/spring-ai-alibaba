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
import java.util.concurrent.TimeUnit;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.observation.graph.GraphObservationHandler;
import com.alibaba.cloud.ai.graph.observation.node.GraphNodeObservationHandler;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Drives the real lifecycle path: the listener creates the observations, Micrometer
 * dispatches them to the registered handlers, and the handlers record meters.
 *
 * This is the wiring that the unit tests cannot cover. It fails as soon as the listener
 * creates an observation without the context type that the handlers declare in
 * supportsContext, because then the handlers are never invoked and the registry stays
 * empty even though the graph ran.
 */
class GraphObservationMetricsWiringTest {

	private static final long OBSERVED_MILLIS = 20L;

	@Test
	void listenerLifecycleProducesCountAndLatencyMeters() {
		SimpleMeterRegistry meters = new SimpleMeterRegistry();
		ObservationRegistry registry = ObservationRegistry.create();
		registry.observationConfig()
			.observationHandler(new GraphNodeObservationHandler(meters))
			.observationHandler(new GraphObservationHandler(meters));

		GraphObservationLifecycleListener listener = new GraphObservationLifecycleListener(registry);
		Map<String, Object> state = new HashMap<>();
		state.put(GraphLifecycleListener.EXECUTION_ID_KEY, "execution-1");

		listener.onStart(StateGraph.START, state, null);
		listener.before("nodeA", state, null, System.currentTimeMillis());
		sleep(OBSERVED_MILLIS);
		listener.after("nodeA", state, null, System.currentTimeMillis());
		listener.onComplete(StateGraph.END, state, null);

		Counter nodeCounter = meters.find("spring.ai.alibaba.graph.node").counter();
		Timer nodeTimer = meters.find("spring.ai.alibaba.graph.node.duration").timer();
		Counter graphCounter = meters.find("spring.ai.alibaba.graph").counter();
		Timer graphTimer = meters.find("spring.ai.alibaba.graph.duration").timer();

		assertNotNull(nodeCounter, "a completed node must be counted through the handler");
		assertEquals(1.0, nodeCounter.count());
		assertNotNull(nodeTimer, "a completed node must record its latency through the handler");
		assertEquals(1, nodeTimer.count());
		assertEquals(1.0, graphCounter.count(), "a completed graph must be counted through the handler");
		assertNotNull(graphTimer, "a completed graph must record its latency through the handler");
		assertEquals(1, graphTimer.count());
		assertEquals(true, nodeTimer.totalTime(TimeUnit.MILLISECONDS) >= OBSERVED_MILLIS / 2);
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
