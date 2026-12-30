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
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeyStrategyFactoryBuilderTest {

	private static final Logger log = LoggerFactory.getLogger(KeyStrategyFactoryBuilderTest.class);

	@Test
	void buildTest() throws Exception {
		KeyStrategyFactory keyStrategyFactory = new KeyStrategyFactoryBuilder().defaultStrategy(KeyStrategy.REPLACE)
			.addStrategy("prop1")
			.build();
		StateGraph workflow = new StateGraph(keyStrategyFactory).addEdge(START, "agent_1")
			.addNode("agent_1", node_async(state -> {
				log.info("agent_1\n{}", state);
				return Map.of("prop1", "test");
			}))
			.addEdge("agent_1", END);

		CompiledGraph app = workflow.compile();

		Optional<OverAllState> result = app.invoke(Map.of(OverAllState.DEFAULT_INPUT_KEY, "test1"));
		System.out.println("result = " + result);
		assertTrue(result.isPresent());

		Map<String, String> expected = Map.of("input", "test1", "prop1", "test");
	}

	@Test
	void reusingBuilderDoesNotChangeEarlierGraphStrategy() throws Exception {
		var builder = new KeyStrategyFactoryBuilder().addStrategy("events", KeyStrategy.APPEND);
		var first = twoStepGraph(builder.build());
		var second = twoStepGraph(builder.addStrategy("events", KeyStrategy.REPLACE).build());

		assertEquals(List.of("first", "second"),
				first.compile().invoke(Map.of()).orElseThrow().value("events").orElseThrow());
		assertEquals("second", second.compile().invoke(Map.of()).orElseThrow().value("events").orElseThrow());
	}

	@Test
	void eachFactoryCallReturnsAnIndependentMap() {
		var builder = new KeyStrategyFactoryBuilder().addStrategy("events", KeyStrategy.APPEND);
		var factory = builder.build();
		var initial = factory.apply();
		initial.clear();
		builder.clearStrategies();

		assertEquals(Map.of("events", KeyStrategy.APPEND), factory.apply());
		assertTrue(builder.build().apply().isEmpty());
	}

	@Test
	void patternMatchesRegisteredKeysWithoutAddingARegexKey() {
		var strategies = KeyStrategy.builder()
			.addStrategy("events.1")
			.addStrategy("events.2")
			.addStrategy("events.2.extra")
			.addPatternStrategy("events\\.\\d+", KeyStrategy.APPEND)
			.build()
			.apply();

		assertEquals(Map.of("events.1", KeyStrategy.APPEND, "events.2", KeyStrategy.APPEND,
				"events.2.extra", KeyStrategy.REPLACE), strategies);
	}

	@Test
	void stringMatchersUpdateOnlyTheMatchingKeysInOrder() {
		var builder = KeyStrategy.builder()
			.addStrategy("event.name")
			.addStrategy("event.id")
			.addStrategy("last.code")
			.addStrategy("other.name")
			.addPrefixStrategy("event.", KeyStrategy.APPEND)
			.addSuffixStrategy(".name", KeyStrategy.MERGE)
			.addContainsStrategy("code", KeyStrategy.APPEND)
			.addStrategy("other.name", KeyStrategy.REPLACE);

		assertEquals(Map.of("event.name", KeyStrategy.MERGE, "event.id", KeyStrategy.APPEND,
				"last.code", KeyStrategy.APPEND, "other.name", KeyStrategy.REPLACE), builder.getStrategies());
	}

	@Test
	void predicateUsesRegisteredNamesAndDoesNotCreateExtraKeys() {
		var builder = KeyStrategy.builder().addStrategy("events").addStrategy("result");
		builder.addPredicateStrategy("events"::equals, KeyStrategy.APPEND);
		var strategies = builder.build().apply();

		assertEquals(Map.of("events", KeyStrategy.APPEND, "result", KeyStrategy.REPLACE), strategies);
		var strategy = strategies.get("events");
		assertEquals(List.of("first", "second"), strategy.apply(strategy.apply(null, "first"), "second"));
	}

	@Test
	void prefixStrategyAccumulatesEventsAcrossNodes() throws Exception {
		var factory = KeyStrategy.builder()
			.addStrategy("events")
			.addPrefixStrategy("event", KeyStrategy.APPEND)
			.build();

		var result = twoStepGraph(factory).compile().invoke(Map.of()).orElseThrow();
		assertEquals(List.of("first", "second"), result.value("events").orElseThrow());
	}

	private static StateGraph twoStepGraph(KeyStrategyFactory factory) throws Exception {
		return new StateGraph(factory).addNode("first", node_async(state -> Map.of("events", "first")))
			.addNode("second", node_async(state -> Map.of("events", "second")))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);
	}

}
