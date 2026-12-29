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
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.streaming.GraphFlux;
import com.alibaba.cloud.ai.graph.streaming.ParallelGraphFlux;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.StreamOptions;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

class GraphFluxMappingTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void mapsEachSourceItemAndKeepsOnlyTheLastResultUnderItsKey(boolean parallel) throws Exception {
		var mapped = new ArrayList<String>();
		var chunks = new ArrayList<String>();
		var source = GraphFlux.of("source", "payload", Flux.just("a", "b"), item -> {
			mapped.add(item);
			return Map.of("value", item);
		}, item -> {
			chunks.add(item);
			return "chunk-" + item;
		});

		var outputs = graph(source, parallel).stream(Map.of()).collectList().block(TIMEOUT);

		assertEquals(List.of("a", "b"), mapped);
		assertEquals(List.of("a", "b"), chunks);
		var items = outputs.stream().filter(output -> output instanceof StreamingOutput<?>)
			.map(output -> (StreamingOutput<?>) output).toList();
		assertEquals(List.of("a", "b"), items.stream().map(StreamingOutput::getOriginData).toList());
		assertEquals(List.of("chunk-a", "chunk-b"), items.stream().map(item -> item.message().getText()).toList());
		assertEquals("source", items.get(0).node());
		var state = outputs.get(outputs.size() - 1).state().data();
		assertEquals(Map.of("value", "b"), state.get("payload"));
		assertFalse(state.containsKey("value"));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void publishesMappedChunksAndStateUpdates(boolean parallel) throws Exception {
		var source = GraphFlux.of("source", "payload", Flux.just(1, 2), n -> n * 10, n -> "item-" + n);
		var events = graph(source, parallel).streamEvents(Map.of(), RunnableConfig.builder().build(), StreamOptions.all())
			.collectList().block(TIMEOUT);

		assertEquals(List.of(new RunEvent.Custom("payload", "item-1"), new RunEvent.Custom("payload", "item-2")),
				events.stream().map(RunEvent::data).filter(RunEvent.Custom.class::isInstance).toList());
		assertEquals(List.of(20), events.stream().map(RunEvent::data).filter(RunEvent.StateUpdate.class::isInstance)
			.map(RunEvent.StateUpdate.class::cast).flatMap(update -> update.writes().stream())
			.filter(write -> write.containsKey("payload")).map(write -> write.get("payload")).toList());
	}

	@Test
	void mapsOriginalChatResponsesBeforeAggregation() throws Exception {
		var first = new ChatResponse(List.of(new Generation(new AssistantMessage("a"))));
		var second = new ChatResponse(List.of(new Generation(new AssistantMessage("b"))));
		var source = GraphFlux.of("source", "payload", Flux.just(first, second),
				response -> "last-" + response.getResult().getOutput().getText(), null);

		var outputs = graph(source, false).stream(Map.of()).collectList().block(TIMEOUT);

		var item = assertInstanceOf(StreamingOutput.class, outputs.stream()
			.filter(output -> output instanceof StreamingOutput<?>).findFirst().orElseThrow());
		assertSame(first, item.getOriginData());
		assertEquals("a", item.message().getText());
		assertEquals("last-b", outputs.get(outputs.size() - 1).state().data().get("payload"));
	}

	@Test
	void customChunkTextKeepsDefaultChatAggregation() throws Exception {
		var first = new ChatResponse(List.of(new Generation(new AssistantMessage("a"))));
		var second = new ChatResponse(List.of(new Generation(new AssistantMessage("b"))));
		var source = GraphFlux.of("source", "payload", Flux.just(first, second), null,
				response -> "display-" + response.getResult().getOutput().getText());

		var outputs = graph(source, false).stream(Map.of()).collectList().block(TIMEOUT);

		var item = assertInstanceOf(StreamingOutput.class, outputs.stream()
			.filter(output -> output instanceof StreamingOutput<?>).findFirst().orElseThrow());
		assertSame(first, item.getOriginData());
		assertEquals("display-a", item.message().getText());
		var result = outputs.get(outputs.size() - 1).state().data().get("payload");
		assertEquals("ab", assertInstanceOf(AssistantMessage.class, result).getText());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void mappedValueDoesNotEmitAnExtraGraphCompletion(boolean parallel) throws Exception {
		var source = GraphFlux.of("source", "payload", Flux.just("a", "b"), item -> "mapped-" + item, null);
		var completions = graph(source, parallel).graphResponseStream(Map.of(), RunnableConfig.builder().build())
			.filter(GraphResponse::isDone).collectList().block(TIMEOUT);

		assertEquals(1, completions.size());
		var state = assertInstanceOf(Map.class, completions.get(0).resultValue().orElseThrow());
		assertEquals("mapped-b", state.get("payload"));
	}

	@Test
	void passesThroughExplicitDoneState() throws Exception {
		var source = GraphFlux.of("source", "payload", Flux.just(GraphResponse.done(Map.of("payload", "done"))),
				item -> fail("mapped a control signal"), item -> fail("formatted a control signal"));

		assertEquals("done", graph(source, false).invoke(Map.of()).orElseThrow().data().get("payload"));
	}

	private static CompiledGraph graph(GraphFlux<?> source, boolean parallel) throws Exception {
		return new StateGraph(() -> Map.of("payload", new ReplaceStrategy()))
			.addNode("generate", node_async(state -> Map.of("streams",
					parallel ? ParallelGraphFlux.of(List.of(source)) : source)))
			.addEdge(START, "generate")
			.addEdge("generate", END)
			.compile();
	}

}
