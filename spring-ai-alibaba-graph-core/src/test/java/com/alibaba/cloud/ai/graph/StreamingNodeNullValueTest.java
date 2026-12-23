/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph;

import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.streaming.GraphFlux;
import com.alibaba.cloud.ai.graph.streaming.ParallelGraphFlux;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A node may return a null value to clear a key. That works for plain nodes and must
 * also work when the same node returns a stream next to it.
 */
class StreamingNodeNullValueTest {

	@Test
	void plainNodeClearsKeyWithNullValue() throws Exception {
		OverAllState state = run(() -> null);

		assertTrue(state.value("note").isEmpty());
		assertEquals("next", state.value("after").orElseThrow());
	}

	@Test
	void fluxNodeClearsKeyWithNullValue() throws Exception {
		OverAllState state = run(() -> Flux.just("a", "b"));

		assertTrue(state.value("note").isEmpty());
		assertEquals("next", state.value("after").orElseThrow());
	}

	@Test
	void graphFluxNodeClearsKeyWithNullValue() throws Exception {
		OverAllState state = run(() -> GraphFlux.of("child", Flux.just("a", "b")));

		assertTrue(state.value("note").isEmpty());
		assertEquals("next", state.value("after").orElseThrow());
	}

	@Test
	void parallelGraphFluxNodeClearsKeyWithNullValue() throws Exception {
		OverAllState state = run(() -> ParallelGraphFlux
			.of(List.of(GraphFlux.of("left", Flux.just("a")), GraphFlux.of("right", Flux.just("b")))));

		assertTrue(state.value("note").isEmpty());
		assertEquals("next", state.value("after").orElseThrow());
	}

	private static OverAllState run(Supplier<Object> stream) throws Exception {
		KeyStrategyFactory keys = () -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("note", new ReplaceStrategy());
			strategies.put("stream", new ReplaceStrategy());
			strategies.put("after", new ReplaceStrategy());
			return strategies;
		};
		StateGraph graph = new StateGraph(keys).addNode("produce", node_async(s -> {
			Map<String, Object> update = new HashMap<>();
			Object value = stream.get();
			if (value != null) {
				update.put("stream", value);
			}
			update.put("note", null);
			return update;
		}))
			.addNode("after", node_async(s -> Map.of("after", "next")))
			.addEdge(START, "produce")
			.addEdge("produce", "after")
			.addEdge("after", END);

		return graph.compile().invoke(Map.of("note", "old")).orElseThrow();
	}

}
