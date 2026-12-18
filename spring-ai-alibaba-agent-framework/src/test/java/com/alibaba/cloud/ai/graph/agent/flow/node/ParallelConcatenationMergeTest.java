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
package com.alibaba.cloud.ai.graph.agent.flow.node;

import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.agent.BaseAgent;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.ParallelAgent;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ConcatenationMergeStrategy joins the sub-agents' answers, in the order the sub-agents
 * were declared.
 */
class ParallelConcatenationMergeTest {

	@Test
	void concatenationJoinsMessageTextNotMessageToString() {
		Map<String, Object> results = new LinkedHashMap<>();
		results.put("intro", new AssistantMessage("Intro"));
		results.put("body", "Body");

		Object merged = new ParallelAgent.ConcatenationMergeStrategy(" | ").merge(results, new OverAllState());

		assertEquals("Intro | Body", merged);
	}

	@Test
	void concatenationSkipsMessagesWithoutText() {
		// The text of an AssistantMessage that only calls tools is empty, not null.
		AssistantMessage toolCallOnly = toolCallOnly();

		assertEquals("A | B", merge(new AssistantMessage("A"), toolCallOnly, new AssistantMessage("B")));
		assertEquals("A", merge(new AssistantMessage("A"), toolCallOnly));
		assertEquals("B", merge(toolCallOnly, new AssistantMessage("B")));
		assertEquals("A | B", merge("A", new AssistantMessage(""), "B"));
	}

	@Test
	void concatenationSkipsEmptyStrings() {
		assertEquals("A | B", merge("A", "", "B"));
		assertEquals("A", merge("A", ""));
		assertEquals("A", merge("", "A"));
	}

	@Test
	void concatenationKeepsWhitespaceOnlyText() {
		assertEquals("A |   | B", merge("A", " ", "B"));
		assertEquals("A |   | B", merge("A", new AssistantMessage(" "), "B"));
	}

	@Test
	void concatenationJoinsTextsOfMessageList() {
		// An output key with an AppendStrategy holds the sub-agent's messages as a list.
		List<Message> appended = List.of(new AssistantMessage("left"));

		assertEquals("left | right", merge(appended, new AssistantMessage("right")));
	}

	@Test
	void concatenationJoinsEveryMessageOfListThatHasText() {
		List<Message> appended = List.of(toolCallOnly(), new AssistantMessage("first"),
				new AssistantMessage("second"));

		assertEquals("first | second | B", merge(appended, "B"));
	}

	@Test
	void concatenationSkipsCollectionsWithoutText() {
		assertEquals("A | B", merge("A", List.of(), List.of(toolCallOnly()), Arrays.asList(null, ""), "B"));
	}

	@Test
	void concatenationJoinsElementsOfOtherCollections() {
		assertEquals("x | y | z", merge(List.of("x", "y"), "z"));
		assertEquals("x | y | z", merge(new LinkedHashSet<>(List.of("x", "y")), "z"));
		assertEquals("x | y | z", merge(Arrays.asList("x", null, List.of(new AssistantMessage("y"))), "z"));
		assertEquals("x | z", merge(Optional.of(List.of(new AssistantMessage("x"))), "z"));
	}

	@Test
	void concatenationKeepsOtherValuesAsStrings() {
		assertEquals("42 | {k=v} | true", merge(42, Map.of("k", "v"), true));
	}

	@Test
	void aggregatorConcatenatesInDeclaredSubAgentOrder() throws Exception {
		List<BaseAgent> subAgents = List.of(mockAgent("out_c"), mockAgent("out_a"), mockAgent("out_b"));
		OverAllState state = new OverAllState(Map.of("out_a", new AssistantMessage("A"), "out_b",
				new AssistantMessage("B"), "out_c", new AssistantMessage("C")));

		EnhancedParallelResultAggregator aggregator = new EnhancedParallelResultAggregator("merged", subAgents,
				new ParallelAgent.ConcatenationMergeStrategy(" | "), null);

		assertEquals("C | A | B", aggregator.apply(state).get("merged"));
	}

	@Test
	void concatenationSkipsNullResults() {
		Map<String, Object> results = new LinkedHashMap<>();
		results.put("a", "A");
		results.put("missing", null);
		results.put("b", "B");

		Object merged = new ParallelAgent.ConcatenationMergeStrategy(" | ").merge(results, new OverAllState());

		assertEquals("A | B", merged);
	}

	@Test
	void concatenationUnwrapsOptionalResults() {
		Map<String, Object> results = new LinkedHashMap<>();
		results.put("a", "A");
		results.put("missing", Optional.empty());
		results.put("b", Optional.of(new AssistantMessage("B")));

		Object merged = new ParallelAgent.ConcatenationMergeStrategy(" | ").merge(results, new OverAllState());

		assertEquals("A | B", merged);
	}

	@Test
	void concatenationOfOnlyMissingResultsIsEmpty() {
		Map<String, Object> results = new LinkedHashMap<>();
		results.put("none", null);
		results.put("empty", Optional.empty());
		results.put("toolCallOnly", toolCallOnly());
		results.put("emptyText", new AssistantMessage(""));
		results.put("emptyString", "");
		results.put("emptyList", List.of());
		results.put("listWithoutText", List.of(toolCallOnly()));

		Object merged = new ParallelAgent.ConcatenationMergeStrategy(" | ").merge(results, new OverAllState());

		// Same value as for no results at all.
		assertEquals("", merged);
	}

	@Test
	void aggregatorSkipsSubAgentThatFinishedWithoutValue() throws Exception {
		OverAllState state = new OverAllState(Map.of("out_a", GraphResponse.done(Map.of("out_a", "A")),
				"out_missing", GraphResponse.done(), "out_b", GraphResponse.done(Map.of("out_b", "B"))));

		assertEquals("A | B", concatenate(state, "out_a", "out_missing", "out_b"));
	}

	@Test
	void aggregatorSkipsSubAgentWhoseResultLacksItsOutputKey() throws Exception {
		OverAllState state = new OverAllState(Map.of("out_a", GraphResponse.done(Map.of("out_a", "A")),
				"out_missing", GraphResponse.done(Map.of("unrelated", "x")), "out_b",
				GraphResponse.done(Map.of("out_b", "B"))));

		assertEquals("A | B", concatenate(state, "out_a", "out_missing", "out_b"));
	}

	@Test
	void aggregatorSkipsSubAgentWithoutStateEntry() throws Exception {
		OverAllState state = new OverAllState(Map.of("out_a", GraphResponse.done(Map.of("out_a", "A")), "out_b",
				GraphResponse.done(Map.of("out_b", "B"))));

		assertEquals("A | B", concatenate(state, "out_a", "out_missing", "out_b"));
	}

	@Test
	void aggregatorMergesToEmptyStringWhenEveryResultIsMissing() throws Exception {
		OverAllState state = new OverAllState(
				Map.of("out_a", GraphResponse.done(), "out_b", GraphResponse.done(Map.of("unrelated", "x"))));

		assertEquals("", concatenate(state, "out_a", "out_b", "out_c"));
	}

	@Test
	void aggregatorSkipsToolCallOnlyMessage() throws Exception {
		OverAllState state = new OverAllState(Map.of("out_a", new AssistantMessage("A"), "out_tools", toolCallOnly(),
				"out_b", new AssistantMessage("B")));

		assertEquals("A | B", concatenate(state, "out_a", "out_tools", "out_b"));
	}

	@Test
	void aggregatorConcatenatesAppendedMessageList() throws Exception {
		OverAllState state = new OverAllState(Map.of("out_left", List.of(new AssistantMessage("left")), "out_right",
				new AssistantMessage("right")));

		assertEquals("left | right", concatenate(state, "out_left", "out_right"));
	}

	@Test
	void parallelAgentConcatenatesSubAgentWithAppendedOutput() throws Exception {
		ReactAgent left = ReactAgent.builder()
			.name("left")
			.outputKey("left_result")
			.outputKeyStrategy(new AppendStrategy())
			.model(new FixedAnswerModel("left"))
			.build();
		ReactAgent right = ReactAgent.builder()
			.name("right")
			.outputKey("right_result")
			.model(new FixedAnswerModel("right"))
			.build();
		ParallelAgent parallel = ParallelAgent.builder()
			.name("parallel")
			.subAgents(List.of(left, right))
			.mergeStrategy(new ParallelAgent.ConcatenationMergeStrategy(" | "))
			.mergeOutputKey("combined")
			.build();

		List<NodeOutput> events = parallel.stream("work").collectList().block(Duration.ofSeconds(30));
		OverAllState state = events.get(events.size() - 1).state();

		assertEquals("left | right", state.value("combined").orElseThrow());
	}

	private static Object merge(Object... results) {
		Map<String, Object> subAgentResults = new LinkedHashMap<>();
		for (int i = 0; i < results.length; i++) {
			subAgentResults.put("out_" + i, results[i]);
		}
		return new ParallelAgent.ConcatenationMergeStrategy(" | ").merge(subAgentResults, new OverAllState());
	}

	private static AssistantMessage toolCallOnly() {
		return AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall("call-1", "function", "search", "{}")))
			.build();
	}

	private static Object concatenate(OverAllState state, String... outputKeys) throws Exception {
		List<BaseAgent> subAgents = Stream.of(outputKeys)
			.map(ParallelConcatenationMergeTest::mockAgent)
			.toList();
		EnhancedParallelResultAggregator aggregator = new EnhancedParallelResultAggregator("merged", subAgents,
				new ParallelAgent.ConcatenationMergeStrategy(" | "), null);
		return aggregator.apply(state).get("merged");
	}

	private static BaseAgent mockAgent(String outputKey) {
		BaseAgent agent = mock(BaseAgent.class);
		when(agent.name()).thenReturn(outputKey + "_agent");
		when(agent.getOutputKey()).thenReturn(outputKey);
		return agent;
	}

	/** A chat model that always gives the same answer. */
	private static final class FixedAnswerModel implements ChatModel {

		private final String answer;

		private FixedAnswerModel(String answer) {
			this.answer = answer;
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			return new ChatResponse(List.of(new Generation(new AssistantMessage(this.answer))));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(call(prompt));
		}

	}

}
