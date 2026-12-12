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
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.agent.BaseAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.ParallelAgent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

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
		// A tool-calling AssistantMessage can have no text.
		Message noText = mock(Message.class);
		Map<String, Object> results = new LinkedHashMap<>();
		results.put("tools", noText);
		results.put("body", "Body");
		results.put("end", new AssistantMessage("End"));

		Object merged = new ParallelAgent.ConcatenationMergeStrategy(" | ").merge(results, new OverAllState());

		assertEquals("Body | End", merged);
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
		results.put("noText", mock(Message.class));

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

}
