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

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.streaming.GraphFlux;
import com.alibaba.cloud.ai.graph.streaming.ParallelGraphFlux;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.StreamOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class GraphFluxInterruptionTest {

	enum StreamType {
		PLAIN, WRAPPED, PARALLEL, PARALLEL_WITH_SIBLING
	}

	@ParameterizedTest
	@EnumSource(StreamType.class)
	void childPauseStopsTheParentUntilResumed(StreamType type) throws Exception {
		var approved = new AtomicBoolean();
		var childConfig = RunnableConfig.builder().threadId("child").build();
		var child = new StateGraph()
			.addNode("ask", node_async(state -> {
				if (approved.get()) {
					return Map.of("answer", "accepted");
				}
				var request = InterruptionMetadata.builder("ask", state).interruptionId("review-1").build();
				return new NodePause(request).withUpdates(Map.of());
			}))
			.addEdge(START, "ask")
			.addEdge("ask", END)
			.compile(withSaver());

		var renders = new AtomicInteger();
		var parent = new StateGraph()
			.addNode("review", node_async(state -> {
				var config = approved.get() ? childConfig.withResume() : childConfig;
				var stream = child.graphResponseStream(Map.of(), config);
				var wrapped = GraphFlux.of("child", "answer", stream);
				Object value = switch (type) {
					case PLAIN -> stream;
					case WRAPPED -> wrapped;
					case PARALLEL -> ParallelGraphFlux.of(List.of(wrapped));
					case PARALLEL_WITH_SIBLING -> ParallelGraphFlux.of(List.of(
							GraphFlux.of("lookup", "data", Flux.just(GraphResponse.done(Map.of("data", "ready")))),
							wrapped));
				};
				return Map.of("answer", value, "marker", "committed");
			}))
			.addNode("render", node_async(state -> {
				renders.incrementAndGet();
				return Map.of("report", state.value("answer").orElseThrow());
			}))
			.addEdge(START, "review")
			.addEdge("review", "render")
			.addEdge("render", END)
			.compile(withSaver());

		var config = RunnableConfig.builder().threadId("parent").build();
		var events = parent.graphResponseStream(Map.of(), config).collectList().block(Duration.ofSeconds(10));
		assertEquals(0, renders.get(), "render ran before approval");
		assertEquals(1, events.stream()
			.filter(event -> event.resultValue().orElse(null) instanceof InterruptionMetadata)
			.count());
		var pause = assertInstanceOf(InterruptionMetadata.class, events.get(events.size() - 1).resultValue().orElse(null));
		assertEquals("review-1", pause.interruptionId().orElseThrow());
		var checkpoint = parent.getState(config);
		assertEquals("review", checkpoint.next());
		assertFalse(checkpoint.state().value("answer").isPresent());
		assertFalse(checkpoint.state().value("data").isPresent());
		assertFalse(checkpoint.state().value("marker").isPresent());

		approved.set(true);
		var result = parent.invoke(Map.of(), config.withResume()).orElseThrow();
		assertEquals(1, renders.get());
		assertEquals("accepted", result.value("report").orElseThrow());
		assertEquals("committed", result.value("marker").orElseThrow());
		if (type == StreamType.PARALLEL_WITH_SIBLING) {
			assertEquals("ready", result.value("data").orElseThrow());
		}
	}

	@Test
	void parallelPausesRetainBothRequestIdsInDeclarationOrder() throws Exception {
		var graph = new StateGraph()
			.addNode("review", node_async(state -> {
				var left = InterruptionMetadata.builder("left", state).interruptionId("a").build();
				var right = InterruptionMetadata.builder("right", state).interruptionId("b").build();
				// Complete the second stream first, independently of scheduler timing.
				Sinks.Empty<Void> rightDone = Sinks.empty();
				var first = rightDone.asMono().thenReturn(GraphResponse.done(left)).flux();
				var second = Flux.just(GraphResponse.done(right)).doFinally(signal -> rightDone.tryEmitEmpty());
				return Map.of("tasks", ParallelGraphFlux.of(List.of(GraphFlux.of("left", first),
						GraphFlux.of("right", second))));
			}))
			.addEdge(START, "review")
			.addEdge("review", END)
			.compile(withSaver());

		var config = RunnableConfig.builder().threadId("both").build();
		var events = graph.streamEvents(Map.of(), config, StreamOptions.all()).collectList().block(Duration.ofSeconds(10));
		assertEquals(1, events.stream().filter(event -> event.type() == RunEvent.Type.NODE_PAUSED).count());
		assertFalse(events.stream().anyMatch(event -> event.type() == RunEvent.Type.STATE_UPDATE
				&& "review".equals(event.scope().nodeId())));
		var last = events.get(events.size() - 1);
		assertEquals(RunEvent.Type.RUN_PAUSED, last.type());
		var pause = assertInstanceOf(RunEvent.Paused.class, last.data()).interruption();
		assertEquals(List.of("a", "b"), pause.pendingInterruptions().stream()
			.map(request -> request.interruptionId().orElseThrow()).toList());
	}

	private static CompileConfig withSaver() {
		return CompileConfig.builder().saverConfig(SaverConfig.builder().register(new MemorySaver()).build()).build();
	}

}
