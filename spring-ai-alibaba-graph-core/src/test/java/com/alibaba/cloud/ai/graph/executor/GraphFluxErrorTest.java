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
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.streaming.GraphFlux;
import com.alibaba.cloud.ai.graph.streaming.ParallelGraphFlux;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GraphFluxErrorTest {

	private final MemorySaver saver = new MemorySaver();

	private final RunnableConfig config = RunnableConfig.builder().threadId("graph-flux-error").build();

	private final AtomicInteger writerCalls = new AtomicInteger();

	private final IllegalArgumentException failure = new IllegalArgumentException("broken-stream");

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void immediateFailureIsReturnedToCaller(boolean parallel) throws Exception {
		CompiledGraph graph = graph(parallel, Flux.error(failure));

		assertFailedRetrieval(graph.invokeAndGetResponse(Map.of(), config));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void failureAfterChunkStopsBeforeCommittingTheNode(boolean parallel) throws Exception {
		CompiledGraph graph = graph(parallel, Flux.just("partial").concatWith(Flux.error(failure)));

		List<GraphResponse<NodeOutput>> responses = graph.graphResponseStream(Map.of(), config)
			.collectList()
			.block(Duration.ofSeconds(10));

		assertTrue(responses.stream().filter(response -> !response.isError() && response.getOutput() != null)
			.map(response -> response.getOutput().join())
			.anyMatch(output -> output instanceof StreamingOutput<?> chunk && "partial".equals(chunk.getOriginData())));
		assertEquals(1, responses.stream().filter(GraphResponse::isError).count());
		assertFailedRetrieval(responses.get(responses.size() - 1));
	}

	private void assertFailedRetrieval(GraphResponse<NodeOutput> response) {
		var checkpoint = saver.get(config).orElseThrow();
		assertAll(() -> assertTrue(response.isError()), () -> assertEquals(0, writerCalls.get()),
				() -> assertEquals(START, checkpoint.getNodeId()),
				() -> assertFalse(checkpoint.getState().containsKey("report")));
		assertSame(failure, assertThrows(CompletionException.class, response.getOutput()::join).getCause());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void successfulRetrievalRunsWriterOnce(boolean parallel) throws Exception {
		CompiledGraph graph = graph(parallel, Flux.just("complete"));

		assertFalse(graph.invokeAndGetResponse(Map.of(), config).isError());
		assertEquals(1, writerCalls.get());
		assertEquals("done", saver.get(config).orElseThrow().getState().get("report"));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void mapperFailureStopsBeforeCommittingTheNode(boolean parallel) throws Exception {
		var documents = GraphFlux.of("retrieve", "doc", Flux.just("partial", "bad"), item -> {
			if (item.equals("bad")) {
				throw failure;
			}
			return item;
		}, null);

		assertFailedRetrieval(graph(parallel, documents).invokeAndGetResponse(Map.of(), config));
		assertFalse(saver.get(config).orElseThrow().getState().containsKey("doc"));
	}

	private CompiledGraph graph(boolean parallel, Flux<String> source) throws Exception {
		return graph(parallel, GraphFlux.of("retrieve", "doc", source));
	}

	private CompiledGraph graph(boolean parallel, GraphFlux<String> documents) throws Exception {
		return new StateGraph(() -> Map.of("doc", new ReplaceStrategy(), "right", new ReplaceStrategy(), "report",
				new ReplaceStrategy()))
			.addNode("retrieve", node_async(state -> {
				if (parallel) {
					var side = GraphFlux.of("side", "right", Flux.just("good"));
					return Map.of("streams", ParallelGraphFlux.of(List.of(documents, side)));
				}
				return Map.of("doc", documents);
			}))
			.addNode("writer", node_async(state -> {
				writerCalls.incrementAndGet();
				return Map.of("report", "done");
			}))
			.addEdge(START, "retrieve")
			.addEdge("retrieve", "writer")
			.addEdge("writer", END)
			.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build()).build());
	}

}
