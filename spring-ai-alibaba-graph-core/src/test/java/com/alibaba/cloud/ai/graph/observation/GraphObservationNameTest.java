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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.StateGraph;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Micrometer assigns the name passed to {@code createNotStarted} to the observation
 * context. A context subclass that overrides {@code getName()} with a domain value
 * silently replaces that name, which renames the observation for every handler that
 * reads it, tracing included. The observations created by the lifecycle listener must
 * keep the names they were created with.
 */
class GraphObservationNameTest {

	@Test
	void observationsKeepTheNameTheyWereCreatedWith() {
		List<String> stoppedNames = new ArrayList<>();
		ObservationRegistry registry = ObservationRegistry.create();
		registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {

			@Override
			public void onStop(Observation.Context context) {
				stoppedNames.add(context.getName());
			}

			@Override
			public boolean supportsContext(Observation.Context context) {
				return true;
			}

		});

		GraphObservationLifecycleListener listener = new GraphObservationLifecycleListener(registry);
		Map<String, Object> state = new HashMap<>();
		state.put(GraphLifecycleListener.EXECUTION_ID_KEY, "execution-1");

		listener.onStart(StateGraph.START, state, null);
		listener.before("nodeA", state, null, System.currentTimeMillis());
		listener.after("nodeA", state, null, System.currentTimeMillis());
		listener.onComplete(StateGraph.END, state, null);

		assertTrue(stoppedNames.contains("spring.ai.alibaba.graph.node.nodeA"),
				"the node observation must keep its prefixed name, got " + stoppedNames);
		assertTrue(stoppedNames.contains("spring.ai.alibaba.graph.graph-execution"),
				"the graph observation must keep its prefixed name, got " + stoppedNames);
	}

}
