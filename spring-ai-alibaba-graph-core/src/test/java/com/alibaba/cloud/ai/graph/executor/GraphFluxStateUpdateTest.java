/*
 * Copyright 2025-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.executor;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.streaming.GraphFlux;
import com.alibaba.cloud.ai.graph.streaming.ParallelGraphFlux;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.StreamOptions;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that a node whose state update contains a {@link GraphFlux} or a
 * {@link ParallelGraphFlux} publishes the resolved stream result through the
 * {@code STATE_UPDATE} (UPDATES) channel, not only through the committed state.
 * <p>
 * Both streaming branches merge the flux result into the state before the checkpoint,
 * but they used to pass only the remaining non-flux entries as the committed writes, so
 * the {@code STATE_UPDATE} payload disagreed with the state a consumer could read.
 */
class GraphFluxStateUpdateTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	@Test
	void singleGraphFluxResultIsPublishedInStateUpdate() throws Exception {
		CompiledGraph graph = singleGraphFluxGraph();

		Streams streams = streamFor(graph, "single-graph-flux", "generate");
		Map<String, Object> writes = streams.writes();

		assertNotNull(writes.get("payload"),
				"STATE_UPDATE must carry the resolved GraphFlux result, but got: " + writes);
		assertTrue(writes.containsKey("side_effect"),
				"STATE_UPDATE must keep the non-flux part of the node update, but got: " + writes);
		assertResolvedResult(streams, "payload");
	}

	@Test
	void parallelGraphFluxResultsArePublishedInStateUpdate() throws Exception {
		CompiledGraph graph = parallelGraphFluxGraph();

		Streams streams = streamFor(graph, "parallel-graph-flux", "fanout");
		Map<String, Object> writes = streams.writes();

		assertNotNull(writes.get("left_result"),
				"STATE_UPDATE must carry the first parallel result, but got: " + writes);
		assertNotNull(writes.get("right_result"),
				"STATE_UPDATE must carry the second parallel result, but got: " + writes);
		assertTrue(writes.containsKey("side_effect"),
				"STATE_UPDATE must keep the non-flux part of the node update, but got: " + writes);
		assertResolvedResult(streams, "left_result");
		assertResolvedResult(streams, "right_result");
	}

	/**
	 * The two channels carry separately built {@link GraphResponse} wrappers over the same
	 * resolved stream result, so compare the published shape rather than object identity.
	 */
	private static void assertResolvedResult(Streams streams, String key) {
		assertTrue(streams.writes().get(key) instanceof GraphResponse,
				"STATE_UPDATE must publish the resolved GraphResponse for " + key + ", but got: "
						+ streams.writes().get(key));
		assertTrue(streams.values().get(key) instanceof GraphResponse,
				"the committed state must hold the resolved GraphResponse for " + key + ", but got: "
						+ streams.values().get(key));
	}

	private static Streams streamFor(CompiledGraph graph, String threadId, String nodeId) {
		StreamOptions options = new StreamOptions(Set.of(RunEvent.Channel.UPDATES, RunEvent.Channel.VALUES), false, false,
				false, 16, 4096);
		AtomicReference<Map<String, Object>> values = new AtomicReference<>();
		List<Map<String, Object>> writes = graph
			.streamEvents(Map.of(), RunnableConfig.builder().threadId(threadId).build(), options)
			.doOnNext(event -> {
				if (event.type() == RunEvent.Type.STATE_VALUE) {
					values.set(((RunEvent.State) event.data()).values());
				}
			})
			.filter(event -> event.type() == RunEvent.Type.STATE_UPDATE)
			.filter(event -> nodeId.equals(event.scope().nodeId()))
			.flatMapIterable(event -> ((RunEvent.StateUpdate) event.data()).writes())
			.collectList()
			.block(TIMEOUT);

		Map<String, Object> merged = new HashMap<>();
		if (writes != null) {
			writes.forEach(merged::putAll);
		}
		Map<String, Object> state = values.get();
		return new Streams(merged, state != null ? state : Map.of());
	}

	private record Streams(Map<String, Object> writes, Map<String, Object> values) {
	}

	private static CompiledGraph singleGraphFluxGraph() throws Exception {
		return new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("payload", new ReplaceStrategy());
			strategies.put("side_effect", new ReplaceStrategy());
			return strategies;
		}).addNode("generate", node_async(state -> {
			Map<String, Object> partialState = new HashMap<>();
			partialState.put("side_effect", "kept");
			partialState.put("payload", GraphFlux.of("generate", "payload", Flux.just("hello")));
			return partialState;
		})).addEdge(START, "generate").addEdge("generate", END).compile();
	}

	private static CompiledGraph parallelGraphFluxGraph() throws Exception {
		return new StateGraph(() -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put("left_result", new ReplaceStrategy());
			strategies.put("right_result", new ReplaceStrategy());
			strategies.put("side_effect", new ReplaceStrategy());
			return strategies;
		}).addNode("fanout", node_async(state -> {
			ParallelGraphFlux parallel = ParallelGraphFlux.of(List.of(
					GraphFlux.of("fanout-left", "left_result", Flux.just("left")),
					GraphFlux.of("fanout-right", "right_result", Flux.just("right"))));
			Map<String, Object> partialState = new HashMap<>();
			partialState.put("side_effect", "kept");
			partialState.put("streams", parallel);
			return partialState;
		})).addEdge(START, "fanout").addEdge("fanout", END).compile();
	}

}
