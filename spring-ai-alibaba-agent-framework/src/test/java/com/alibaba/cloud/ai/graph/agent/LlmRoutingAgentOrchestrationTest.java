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
package com.alibaba.cloud.ai.graph.agent;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.agent.flow.agent.LlmRoutingAgent;
import com.alibaba.cloud.ai.graph.agent.flow.node.RoutingNode;
import com.alibaba.cloud.ai.graph.agent.hook.ModelHook;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.internal.node.ParallelNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LlmRoutingAgentOrchestrationTest {

	private static final String DUPLICATE_ROUTE = """
			{"agents":[{"agent":"weather","query":"Tokyo"},{"agent":"weather","query":"Kyoto"}]}
			""";

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void modelHooksWrapTheRoutingDecisionBeforeDispatch(boolean parallel) throws Exception {
		var events = new CopyOnWriteArrayList<String>();
		var hook = new ModelHook() {
			@Override
			public String getName() {
				return "record_order";
			}

			@Override
			public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
				events.add("before");
				return super.beforeModel(state, config);
			}

			@Override
			public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
				events.add("after");
				return super.afterModel(state, config);
			}
		};
		ChatModel model = prompt -> {
			if (prompt.getSystemMessage().getText().startsWith("Synthesize these search results")) {
				events.add("synthesis");
				return response("combined");
			}
			events.add("router");
			return response(parallel ? """
					{"agents":[{"agent":"weather","query":"Tokyo"},{"agent":"rail","query":"Kyoto"}]}
					""" : """
					{"agents":[{"agent":"weather","query":"Tokyo"}]}
					""");
		};
		var router = LlmRoutingAgent.builder().name("router").model(model).hooks(hook)
				.subAgents(List.of(recordingSpecialist("weather", events), recordingSpecialist("rail", events))).build();

		var result = router.invoke("Plan a trip").orElseThrow();

		assertEquals(List.of("before", "router", "after"), events.subList(0, 3));
		if (parallel) {
			assertEquals(List.of("rail", "weather"), events.subList(3, 5).stream().sorted().toList());
			assertEquals(List.of("synthesis"), events.subList(5, events.size()));
			assertEquals("combined", result.value("merged_result").orElseThrow());
		}
		else {
			assertEquals(List.of("weather"), events.subList(3, events.size()));
			assertEquals("weather answer", result.value("merged_result").orElseThrow());
		}
	}

	private static ReactAgent recordingSpecialist(String name, List<String> events) {
		return ReactAgent.builder().name(name).description(name).instruction("{" + name + "_input}")
				.outputKey(name + "_result").model(prompt -> {
					events.add(name);
					return response(name + " answer");
				}).build();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void resumesLegacyRoutingCheckpointWithoutReusingThePreviousTurn(boolean previousTurn) throws Exception {
		var saver = new MemorySaver();
		var run = RunnableConfig.builder().threadId("legacy").build();
		var state = new HashMap<String, Object>();
		state.put("messages", List.of(new UserMessage("Train to Kyoto")));
		if (previousTurn) {
			state.put(RoutingNode.selectionKey("router"), List.of("weather"));
			state.put("weather_input", "Tokyo");
			state.put("weather_result", "sunny");
		}
		// The old routing node was transparent. Dispatch was still responsible for this turn's decision.
		saver.put(run, Checkpoint.builder().nodeId("router_routing")
				.nextNodeId(ParallelNode.formatNodeId("router_routing")).state(state).build());
		var events = new CopyOnWriteArrayList<String>();
		var router = LlmRoutingAgent.builder().name("router").saver(saver).model(prompt -> {
			events.add("router");
			return response("""
					{"agents":[{"agent":"rail","query":"Kyoto"}]}
					""");
		}).subAgents(List.of(recordingSpecialist("weather", events), recordingSpecialist("rail", events))).build();

		var result = router.invoke(Map.of(), run.withResume()).orElseThrow();

		assertEquals(List.of("router", "rail"), events);
		assertEquals("Kyoto", result.value("rail_input").orElseThrow());
		assertEquals("rail answer", result.value("merged_result").orElseThrow());
	}

	@Test
	void resumesCurrentRoutingCheckpointWithoutRepeatingTheDecision() throws Exception {
		var events = new CopyOnWriteArrayList<String>();
		var compile = CompileConfig.builder().interruptAfter("router_routing").build();
		var router = LlmRoutingAgent.builder().name("router").compileConfig(compile).saver(new MemorySaver())
				.model(prompt -> {
					events.add("router");
					return response("""
							{"agents":[{"agent":"weather","query":"Tokyo"}]}
							""");
				}).subAgents(List.of(recordingSpecialist("weather", events))).build();
		var run = RunnableConfig.builder().threadId("current").build();

		assertTrue(router.invokeAndGetOutput("Forecast", run).orElseThrow() instanceof InterruptionMetadata);
		assertEquals(List.of("router"), events);
		var result = router.invoke(Map.of(), run.withResume()).orElseThrow();

		assertEquals(List.of("router", "weather"), events);
		assertEquals("weather answer", result.value("merged_result").orElseThrow());
	}

	@Test
	void retriesDuplicateNamesBeforeDispatchingTheCorrectedQuery() throws Exception {
		var routes = new AtomicInteger();
		var calls = new CopyOnWriteArrayList<Prompt>();
		ChatModel model = prompt -> {
			if (routes.incrementAndGet() == 1) {
				return response(DUPLICATE_ROUTE);
			}
			String feedback = prompt.getUserMessage().getText();
			assertTrue(feedback.contains("weather") && feedback.contains("once"));
			return response("""
					{"agents":[{"agent":"weather","query":"Tokyo and Kyoto"}]}
					""");
		};
		var router = LlmRoutingAgent.builder().name("router").model(model)
				.subAgents(List.of(specialist("weather", calls))).build();

		var result = router.invoke("Compare the forecasts").orElseThrow();

		assertEquals(2, routes.get());
		assertEquals(1, calls.size());
		assertTrue(calls.get(0).getInstructions().stream().map(Message::getText).anyMatch("Tokyo and Kyoto"::equals));
		assertEquals("weather answer", result.value("merged_result").orElseThrow());
	}

	@Test
	void rejectsPersistentDuplicatesWithoutCallingTheSpecialist() {
		var routes = new AtomicInteger();
		var calls = new CopyOnWriteArrayList<Prompt>();
		var router = LlmRoutingAgent.builder().name("router").model(prompt -> {
			routes.incrementAndGet();
			return response(DUPLICATE_ROUTE);
		}).subAgents(List.of(specialist("weather", calls))).build();

		assertThrows(IllegalStateException.class, () -> router.invoke("Compare the forecasts"));
		assertEquals(3, routes.get());
		assertTrue(calls.isEmpty());
	}

	@Test
	void routesTheOriginalRequestToFallbackAfterPersistentDuplicates() throws Exception {
		var routes = new AtomicInteger();
		var weatherCalls = new CopyOnWriteArrayList<Prompt>();
		var fallbackCalls = new CopyOnWriteArrayList<Prompt>();
		var router = LlmRoutingAgent.builder().name("router").model(prompt -> {
			routes.incrementAndGet();
			return response(DUPLICATE_ROUTE);
		}).subAgents(List.of(specialist("weather", weatherCalls), specialist("general", fallbackCalls)))
				.fallbackAgent("general").build();

		var result = router.invoke("Compare Tokyo and Kyoto").orElseThrow();

		assertEquals(3, routes.get());
		assertTrue(weatherCalls.isEmpty());
		assertEquals(1, fallbackCalls.size());
		assertEquals("Compare Tokyo and Kyoto", result.value("general_input").orElseThrow());
		assertEquals("general answer", result.value("merged_result").orElseThrow());
	}

	private static ReactAgent specialist(String name, List<Prompt> calls) {
		return ReactAgent.builder().name(name).description(name).instruction("{" + name + "_input}")
				.outputKey(name + "_result").model(prompt -> {
					calls.add(prompt);
					return response(name + " answer");
				}).build();
	}

	@Test
	void combinesTheCurrentTurnParallelResultsAndSkipsStaleOutputOnTheNextTurn() throws Exception {
		var routes = new AtomicInteger();
		var merges = new AtomicInteger();
		var leftCalls = new AtomicInteger();
		var rightCalls = new AtomicInteger();
		ChatModel routerModel = prompt -> {
			String system = prompt.getSystemMessage().getText();
			if (system.startsWith("Synthesize these search results")) {
				merges.incrementAndGet();
				assertTrue(system.contains("original query"));
				String sources = prompt.getUserMessage().getText();
				assertTrue(sources.contains("left answer") && sources.contains("right answer 1"));
				return response("synthesized answer");
			}
			int turn = routes.incrementAndGet();
			return response(turn == 1 ? """
					{"agents":[{"agent":"left","query":"left-specific"},{"agent":"right","query":"right-specific"}]}
					""" : """
					{"agents":[{"agent":"right","query":"right-specific"}]}
					""");
		};
		var left = ReactAgent.builder().name("left").description("Left specialist").instruction("{left_input}")
				.outputKey("left_result").model(prompt -> {
					leftCalls.incrementAndGet();
					assertTrue(prompt.getInstructions().stream().map(Message::getText).anyMatch("left-specific"::equals));
					return response("left answer");
				}).build();
		var right = ReactAgent.builder().name("right").description("Right specialist").instruction("{right_input}")
				.outputKey("right_result").model(prompt -> {
					assertTrue(prompt.getInstructions().stream().map(Message::getText).anyMatch("right-specific"::equals));
					return response("right answer " + rightCalls.incrementAndGet());
				}).build();
		var router = LlmRoutingAgent.builder().name("router").model(routerModel).subAgents(List.of(left, right)).build();
		var run = RunnableConfig.builder().threadId("parallel-router").build();

		var first = router.invoke("original query", run).orElseThrow();
		assertEquals("synthesized answer", first.value("merged_result").orElseThrow());
		assertEquals(1, merges.get());
		var second = router.invoke("follow-up for right only", run).orElseThrow();
		assertEquals("right answer 2", second.value("merged_result").orElseThrow());
		assertEquals(1, leftCalls.get());
		assertEquals(2, rightCalls.get());
		assertEquals(2, routes.get());
		assertEquals(1, merges.get());
	}

	private static ChatResponse response(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}

}
