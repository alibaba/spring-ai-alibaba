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

/**
 * A failed node dispatches both the error and the stop callback for the same
 * observation, because the lifecycle listener calls {@code error(ex)} and then
 * {@code stop()}. Accounting therefore has to happen in one place only, otherwise a
 * single failure is counted twice and it is also counted as a success.
 */
class GraphObservationErrorAccountingTest {

	private static final String NODE_METER = "spring.ai.alibaba.graph.node";

	private static final String NODE_SUCCESS_TAG = "spring.ai.alibaba.graph.node.success";

	private static final String NODE_DURATION_METER = "spring.ai.alibaba.graph.node.duration";

	private static final String GRAPH_METER = "spring.ai.alibaba.graph";

	private static final String GRAPH_SUCCESS_TAG = "spring.ai.alibaba.graph.success";

	private static final String GRAPH_DURATION_METER = "spring.ai.alibaba.graph.duration";

	@Test
	void failureIsCountedOnceAndNotAsSuccess() {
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
		listener.onError("nodeA", state, new IllegalStateException("node failed"), null);

		assertEquals(1.0, counterCount(meters, NODE_METER, NODE_SUCCESS_TAG, "false"),
				"the failed node must be counted exactly once as a failure");
		assertEquals(0.0, counterCount(meters, NODE_METER, NODE_SUCCESS_TAG, "true"),
				"the failed node must not also be counted as a success");
		assertEquals(1, timerCount(meters, NODE_DURATION_METER, NODE_SUCCESS_TAG, "false"),
				"the failed node must record exactly one latency sample");
		assertEquals(0, timerCount(meters, NODE_DURATION_METER, NODE_SUCCESS_TAG, "true"));

		assertEquals(1.0, counterCount(meters, GRAPH_METER, GRAPH_SUCCESS_TAG, "false"),
				"the failed graph must be counted exactly once as a failure");
		assertEquals(0.0, counterCount(meters, GRAPH_METER, GRAPH_SUCCESS_TAG, "true"),
				"the failed graph must not also be counted as a success");
		assertEquals(1, timerCount(meters, GRAPH_DURATION_METER, GRAPH_SUCCESS_TAG, "false"));
		assertEquals(0, timerCount(meters, GRAPH_DURATION_METER, GRAPH_SUCCESS_TAG, "true"));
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
