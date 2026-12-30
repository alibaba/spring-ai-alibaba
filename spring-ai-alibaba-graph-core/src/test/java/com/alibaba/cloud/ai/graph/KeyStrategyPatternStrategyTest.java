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
package com.alibaba.cloud.ai.graph;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the pattern based strategy registrations of
 * {@link KeyStrategyFactoryBuilder}.
 */
class KeyStrategyPatternStrategyTest {

	@Test
	void patternStrategyAppliesToEveryMatchingKey() throws Exception {
		var factory = KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build();

		var result = twoStepGraph(factory).compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void patternStrategyLeavesNonMatchingKeysAlone() throws Exception {
		var factory = KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build();

		var graph = new StateGraph(factory)
			.addNode("first", node_async(state -> Map.of("messages.a", List.of("first"), "events", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("messages.a", List.of("second"), "events", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);

		var result = graph.compile().invoke(Map.of()).orElseThrow();

		// The key does not match the pattern, so it keeps the default replace strategy
		// and only holds the value of the last node.
		assertEquals(List.of("second"), result.value("events").orElseThrow());
	}

	@Test
	void predicateStrategyAppliesToEveryMatchingKey() throws Exception {
		var factory = KeyStrategy.builder()
			.addPredicateStrategy(key -> key.startsWith("messages."), KeyStrategy.APPEND)
			.build();

		var result = twoStepGraph(factory).compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void suffixStrategyAppliesToEveryMatchingKey() throws Exception {
		var factory = KeyStrategy.builder()
			.addSuffixStrategy(".a", KeyStrategy.APPEND)
			.build();

		var result = twoStepGraph(factory).compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void prefixStrategyAppliesToEveryMatchingKey() throws Exception {
		var factory = KeyStrategy.builder()
			.addPrefixStrategy("messages.", KeyStrategy.APPEND)
			.build();

		var result = twoStepGraph(factory).compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void containsStrategyAppliesToEveryMatchingKey() throws Exception {
		var factory = KeyStrategy.builder()
			.addContainsStrategy("essages.", KeyStrategy.APPEND)
			.build();

		var result = twoStepGraph(factory).compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void anExactStrategyWinsOverAMatchingRule() throws Exception {
		var factory = KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.addStrategy("messages.a", KeyStrategy.REPLACE)
			.build();

		var result = twoStepGraph(factory).compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void theLastMatchingRuleWins() throws Exception {
		var factory = KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.REPLACE)
			.addPatternStrategy("messages\\.a", KeyStrategy.APPEND)
			.build();

		var result = twoStepGraph(factory).compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void aRuleIsKeptWhenTheStrategyMapIsCopied() throws Exception {
		var factory = KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build();

		var graph = twoStepGraph(factory);
		var compiled = graph.compile();

		// The state is copied while the graph runs, the rule has to survive the copy.
		var result = compiled.invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void aRuleDoesNotApplyToAKeyThatIsNotWrittenToTheState() throws Exception {
		var factory = KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build();

		var strategies = factory.apply();

		assertNull(strategies.get("messages.a"));
	}

	@Test
	void aRuleIsNotRegisteredAsAStateKey() throws Exception {
		var factory = KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build();

		var strategies = factory.apply();

		assertTrue(strategies.keySet().stream().noneMatch(key -> key.contains("messages\\..*")));
	}

	@Test
	void anExplicitStrategyStillWinsOverTheDefaultStrategy() throws Exception {
		var factory = KeyStrategy.builder()
			.defaultStrategy(KeyStrategy.REPLACE)
			.addStrategy("messages.a", KeyStrategy.APPEND)
			.build();

		var result = twoStepGraph(factory).compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void aRuleOfASubgraphAppliesInsideTheSubgraph() throws Exception {
		var subGraph = new StateGraph("sub", KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build())
			.addNode("first", node_async(state -> Map.of("messages.a", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("messages.a", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);

		var mainGraph = new StateGraph("main", KeyStrategy.builder().addStrategy("other", KeyStrategy.REPLACE).build())
			.addNode("sub", subGraph)
			.addEdge(START, "sub")
			.addEdge("sub", END);

		var result = mainGraph.compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void aRuleDoesNotShowUpAsAStateKeyOfTheParentGraph() throws Exception {
		var subGraph = new StateGraph("sub", KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build())
			.addNode("first", node_async(state -> Map.of("messages.a", List.of("first"))))
			.addEdge(START, "first")
			.addEdge("first", END);

		var mainGraph = new StateGraph("main", KeyStrategy.builder().addStrategy("other", KeyStrategy.REPLACE).build())
			.addNode("sub", subGraph)
			.addEdge(START, "sub")
			.addEdge("sub", END);

		var keys = mainGraph.compile().getKeyStrategyMap().keySet();

		assertTrue(keys.contains("other"));
		assertFalse(keys.contains("messages\\..*"));
	}

	@Test
	void theBuilderDoesNotReportARuleAsAStrategy() {
		var builder = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND);

		assertEquals(0, builder.getStrategyCount());
		assertTrue(builder.getStrategies().isEmpty());
	}

	@Test
	void theBuilderReportsAKeyThatARuleMatches() {
		var builder = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND);

		assertTrue(builder.hasStrategy("messages.a"));
		assertFalse(builder.hasStrategy("events"));
	}

	@Test
	void aRuleIsNotSharedBetweenTwoFactoriesOfTheSameBuilder() throws Exception {
		var builder = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND);
		var first = builder.build();
		builder.addPatternStrategy("messages\\.a", KeyStrategy.REPLACE);

		var result = twoStepGraph(first).compile().invoke(Map.of()).orElseThrow();

		// The later registration must not reach the factory that was built before it.
		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void clearingTheStrategiesRemovesTheRulesAsWell() throws Exception {
		var builder = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND);
		builder.clearStrategies();

		var result = twoStepGraph(builder.build()).compile().invoke(Map.of()).orElseThrow();

		// The rule is gone, so the key keeps the default replace strategy.
		assertEquals(List.of("second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void aFactoryWithoutAnyRuleKeepsThePlainStrategies() {
		var strategies = KeyStrategy.builder().addStrategy("events", KeyStrategy.APPEND).build().apply();

		assertEquals(Map.of("events", KeyStrategy.APPEND), strategies);
	}

	@Test
	void thePublicStrategyMapHoldsNoReservedKey() throws Exception {
		var factory = KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.addStrategy("events", KeyStrategy.REPLACE)
			.build();

		var keys = factory.apply().keySet();

		// The rules travel on their own channel, so the map only holds the strategies
		// of the exact keys.
		assertEquals(Set.of("events"), keys);
	}

	@Test
	void thePublicStrategyMapOfAGraphHoldsNoReservedKey() throws Exception {
		var factory = KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.addStrategy("events", KeyStrategy.REPLACE)
			.build();

		var keys = twoStepGraph(factory).compile().getKeyStrategyMap().keySet();

		assertTrue(keys.contains("events"));
		assertTrue(keys.stream().noneMatch(key -> key.contains("messages\\..*")));
	}

	@Test
	void aStateKeyNamedLikeTheFormerReservedKeyWorksNormally() throws Exception {
		var factory = KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.addStrategy("__key_strategy_rules__", KeyStrategy.APPEND)
			.build();

		var graph = new StateGraph(factory)
			.addNode("first", node_async(state -> Map.of("__key_strategy_rules__", List.of("first"),
					"messages.a", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("__key_strategy_rules__", List.of("second"),
					"messages.a", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);

		var result = graph.compile().invoke(Map.of()).orElseThrow();

		// The key is an ordinary state key with the strategy that was registered for
		// it, and it never shows up as a rule.
		assertEquals(List.of("first", "second"), result.value("__key_strategy_rules__").orElseThrow());
		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void aCustomFactoryThatOnlyImplementsTheOldInterfaceStillWorks() throws Exception {
		// A factory that is written before the rules existed only knows exact keys.
		KeyStrategyFactory factory = () -> Map.of("messages.a", KeyStrategy.APPEND);

		var result = twoStepGraph(factory).compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void theRulesOfTwoSubgraphsBothKeepApplying() throws Exception {
		var firstSubGraph = new StateGraph("first", KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build())
			.addNode("first", node_async(state -> Map.of("messages.a", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("messages.a", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);

		var secondSubGraph = new StateGraph("second", KeyStrategy.builder()
			.addPatternStrategy("events\\..*", KeyStrategy.APPEND)
			.build())
			.addNode("first", node_async(state -> Map.of("events.a", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("events.a", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);

		var mainGraph = new StateGraph("main", KeyStrategy.builder().addStrategy("other", KeyStrategy.REPLACE).build())
			.addNode("firstSub", firstSubGraph)
			.addNode("secondSub", secondSubGraph)
			.addEdge(START, "firstSub")
			.addEdge("firstSub", "secondSub")
			.addEdge("secondSub", END);

		var result = mainGraph.compile().invoke(Map.of()).orElseThrow();

		// The rule of the first subgraph must not replace the rule of the second one.
		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
		assertEquals(List.of("first", "second"), result.value("events.a").orElseThrow());
	}

	private static StateGraph twoStepGraph(KeyStrategyFactory factory) throws Exception {
		return new StateGraph(factory).addNode("first", node_async(state -> Map.of("messages.a", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("messages.a", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);
	}

}
