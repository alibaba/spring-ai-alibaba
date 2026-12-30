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

import com.alibaba.cloud.ai.graph.action.AsyncMultiCommandAction;
import com.alibaba.cloud.ai.graph.action.MultiCommand;
import com.alibaba.cloud.ai.graph.action.Send;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the acceptance criteria of the pattern based key strategies: the rules
 * stay immutable once the graph is built, the rules survive a checkpoint round trip,
 * the processed data keeps its old constructors, and the rules of a parent graph and
 * of a sub graph have a defined precedence.
 */
class KeyStrategyPatternAcceptanceTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(20);

	@Test
	void aRuleThatIsAddedAfterTheGraphIsBuiltDoesNotReachTheCompiledGraph() throws Exception {
		var builder = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND);
		var graph = twoStepGraph(builder.build());

		// The rule is added after the factory was handed out, so it must not change
		// the graph that was built from that factory.
		builder.addPatternStrategy("events\\..*", KeyStrategy.REPLACE);
		var compiled = graph.compile();

		assertEquals(1, compiled.getKeyStrategyRules().size());
		assertEquals(List.of("first", "second"), compiled.invoke(Map.of()).orElseThrow().value("messages.a").orElseThrow());
	}

	@Test
	void theRulesOfAFactoryAreAnImmutableCopy() {
		var builder = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND);
		var factory = builder.build();

		var rules = factory.rules();

		assertThrows(UnsupportedOperationException.class, () -> rules.add(null));
		assertThrows(UnsupportedOperationException.class, () -> rules.clear());
		// The factory hands out the same immutable snapshot every time, so a caller
		// cannot change the rules of the factory.
		assertSame(rules, factory.rules());
	}

	@Test
	void theRulesOfTheBuilderAreAnImmutableCopy() {
		var builder = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND);

		var rules = builder.getRules();

		assertThrows(UnsupportedOperationException.class, () -> rules.add(null));
		assertThrows(UnsupportedOperationException.class, () -> rules.clear());
	}

	@Test
	void theRulesOfTheGraphAreAnImmutableCopy() throws Exception {
		var graph = twoStepGraph(KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND).build());

		var rules = graph.compile().getKeyStrategyRules();

		assertThrows(UnsupportedOperationException.class, () -> rules.add(null));
		assertThrows(UnsupportedOperationException.class, () -> rules.clear());
	}

	@Test
	void theStateDoesNotSerializeTheRules() throws Exception {
		var factory = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND).build();
		var state = new OverAllState(Map.of("messages.a", List.of("first")), factory.apply(), factory.rules(), null);

		// The rules hold a lambda, so the state cannot be serialized as a Java object.
		// The state itself never is: the checkpoint stores the data of the state, and
		// the rules are rebuilt from the graph when the state is read back.
		assertThrows(java.io.NotSerializableException.class, () -> {
			var bytes = new ByteArrayOutputStream();
			try (var out = new ObjectOutputStream(bytes)) {
				out.writeObject(state);
			}
		});
	}

	@Test
	void aRuleStillAppliesAfterACheckpointRoundTrip() throws Exception {
		var factory = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND).build();
		var definition = new StateGraph(factory)
			.addNode("first", node_async(state -> Map.of("messages.a", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("messages.a", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);

		var saver = MemorySaver.builder().build();
		var config = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.build();
		var compiled = definition.compile(config);
		var thread = RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build();

		var result = compiled.invoke(Map.of(), thread).orElseThrow();
		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());

		// The checkpoint holds the data of the state, not the rules. The rules are
		// rebuilt from the graph when the checkpoint is read back, so the rule still
		// applies to a state that was restored from the checkpoint.
		var restored = compiled.getState(thread);
		assertEquals(List.of("first", "second"), restored.state().value("messages.a").orElseThrow());
		assertTrue(restored.state()
			.keyStrategyRules()
			.stream()
			.anyMatch(rule -> rule.matches("messages.a")));
	}

	@Test
	void aRuleStillAppliesToAStateThatIsRestoredFromTheCheckpointOfAnotherGraph() throws Exception {
		var factory = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND).build();
		var definition = new StateGraph(factory)
			.addNode("first", node_async(state -> Map.of("messages.a", List.of("first"))))
			.addEdge(START, "first")
			.addEdge("first", END);

		var saver = MemorySaver.builder().build();
		var config = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.build();
		var thread = RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build();

		var first = definition.compile(config);
		first.invoke(Map.of(), thread);
		var head = first.getState(thread).config();

		// A second graph reads the checkpoint of the first one. The rule of the second
		// graph has to apply to the state that it reads back.
		var second = definition.compile(config);
		var restored = second.getState(head);

		assertTrue(restored.state().keyStrategyRules().stream().anyMatch(rule -> rule.matches("messages.a")));
	}

	@Test
	void theProcessedDataKeepsTheConstructorOfThePreviousSignature() {
		var nodes = new StateGraph.Nodes();
		var edges = new StateGraph.Edges();

		// The constructor of the previous signature still exists, so that a caller
		// that builds the record by hand keeps compiling.
		var processed = new ProcessedNodesEdgesAndConfig(nodes, edges, java.util.Set.of(), java.util.Set.of(), Map.of(),
				Map.of(), Map.of());

		assertTrue(processed.keyStrategyRules().isEmpty());
		assertEquals(Map.of(), processed.keyStrategyMap());
	}

	@Test
	void theRuleOfTheParentGraphWinsOverTheRuleOfTheSubGraph() throws Exception {
		var subGraph = new StateGraph("sub", KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build())
			.addNode("first", node_async(state -> Map.of("messages.a", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("messages.a", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);

		// The parent graph registers a rule for the same shape of keys, and it is
		// added last, so it is the one that wins.
		var mainGraph = new StateGraph("main", KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.REPLACE)
			.build())
			.addNode("sub", subGraph)
			.addEdge(START, "sub")
			.addEdge("sub", END);

		var rules = mainGraph.compile().getKeyStrategyRules();

		// The rule of the sub graph is still there, it is only shadowed by the rule of
		// the parent graph, because the parent graph is the one that is added last.
		assertEquals(2, rules.size());
		assertEquals(KeyStrategy.REPLACE, KeyStrategyResolver.resolve(mainGraph.compile().getKeyStrategyMap(), rules,
				"messages.a"));
	}

	@Test
	void theRuleOfTheSubGraphAppliesWhenTheParentGraphHasNoRuleForIt() throws Exception {
		var subGraph = new StateGraph("sub", KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build())
			.addNode("first", node_async(state -> Map.of("messages.a", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("messages.a", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);

		var mainGraph = new StateGraph("main", KeyStrategy.builder().addPatternStrategy("events\\..*", KeyStrategy.REPLACE)
			.build())
			.addNode("sub", subGraph)
			.addEdge(START, "sub")
			.addEdge("sub", END);

		var result = mainGraph.compile().invoke(Map.of()).orElseThrow();

		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void anExactlyRegisteredKeyOfTheParentGraphWinsOverTheRuleOfTheSubGraph() throws Exception {
		var subGraph = new StateGraph("sub", KeyStrategy.builder()
			.addPatternStrategy("messages\\..*", KeyStrategy.APPEND)
			.build())
			.addNode("first", node_async(state -> Map.of("messages.a", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("messages.a", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);

		var mainGraph = new StateGraph("main",
				KeyStrategy.builder().addStrategy("messages.a", KeyStrategy.REPLACE).build())
			.addNode("sub", subGraph)
			.addEdge(START, "sub")
			.addEdge("sub", END);

		var result = mainGraph.compile().invoke(Map.of()).orElseThrow();

		// The exact registration names one key, so it wins over the rule of the sub
		// graph that names a shape of keys.
		assertEquals(List.of("second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void theStateOfTheGraphCarriesTheRulesOfTheGraph() throws Exception {
		var factory = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND).build();
		var compiled = twoStepGraph(factory).compile();

		var state = compiled.cloneState(Map.of("messages.a", List.of("first")));

		assertFalse(state.keyStrategyRules().isEmpty());
		assertTrue(state.containStrategy("messages.a"));
	}

	@Test
	void theCheckpointOfTheGraphDoesNotHoldTheRules() throws Exception {
		var factory = KeyStrategy.builder().addPatternStrategy("messages\\..*", KeyStrategy.APPEND).build();
		var saver = MemorySaver.builder().build();
		var config = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.build();
		var compiled = twoStepGraph(factory).compile(config);
		var thread = RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build();

		compiled.invoke(Map.of(), thread);

		BaseCheckpointSaver checkpointSaver = compiled.compileConfig.checkpointSaver().orElseThrow();
		var checkpoints = checkpointSaver.list(thread);
		assertFalse(checkpoints.isEmpty());
		for (Checkpoint checkpoint : checkpoints) {
			// The checkpoint holds the data of the state, never the rules of the graph.
			assertFalse(checkpoint.getState().containsKey("__key_strategy_rules__"));
		}
	}

	@Test
	void untrackedKeysDoNotHideRules() throws Exception {
		var factory = KeyStrategy.builder().addPrefixStrategy("messages.", KeyStrategy.APPEND).build();
		var compiled = twoStepGraph(factory)
			.compile(CompileConfig.builder().untrackedCheckpointKeys("messages.a").build());
		var state = compiled.invoke(Map.of()).orElseThrow();
		assertEquals(List.of("first", "second"), state.value("messages.a").orElseThrow());
	}

	@Test
	void invocationRetainsTheInitialStatesRules() throws Exception {
		var factory = KeyStrategy.builder().addPrefixStrategy("messages.", KeyStrategy.APPEND).build();
		var initial = OverAllStateBuilder.builder().withKeyStrategyRules(factory.rules()).build();
		var compiled = twoStepGraph(KeyStrategy.builder().build()).compile();
		var result = compiled.invoke(initial, RunnableConfig.builder().build()).orElseThrow();
		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
		assertTrue(result.containStrategy("messages.a"));
	}

	@Test
	void enclosingInlineGraphTakesPrecedenceOverItsOwnChild() throws Exception {
		var leaf = twoStepGraph(KeyStrategy.builder().addPrefixStrategy("messages.", KeyStrategy.APPEND).build());
		var middle = new StateGraph("middle",
				KeyStrategy.builder().addPrefixStrategy("messages.", KeyStrategy.REPLACE).build())
			.addNode("leaf", leaf).addEdge(START, "leaf").addEdge("leaf", END);
		var graph = new StateGraph().addNode("middle", middle).addEdge(START, "middle").addEdge("middle", END);
		var compiled = graph.compile();
		assertEquals(KeyStrategy.REPLACE,
				KeyStrategyResolver.resolve(compiled.getKeyStrategyMap(), compiled.getKeyStrategyRules(), "messages.a"));
	}

	@Test
	void clonedAndRestoredFallbacksYieldToInvocationRules() throws Exception {
		var graph = twoStepGraph(KeyStrategy.builder().build())
			.compile(CompileConfig.builder().untrackedCheckpointKeys("messages.a").build());
		var rules = KeyStrategy.builder().addPrefixStrategy("messages.", KeyStrategy.APPEND).build().rules();
		var run = RunnableConfig.builder().threadId("original").build();
		graph.invoke(Map.of(), run);
		for (var initial : List.of(graph.cloneState(Map.of()), graph.getState(run).state())) {
			initial.registerKeyStrategyRules(rules);
			var result = graph.invoke(initial, RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build())
				.orElseThrow();
			assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
		}
	}

	@Test
	void explicitReplaceOnACloneStillBeatsAnInvocationRule() throws Exception {
		var graph = twoStepGraph(KeyStrategy.builder().build())
			.compile(CompileConfig.builder().untrackedCheckpointKeys("messages.a").build());
		var rules = KeyStrategy.builder().addPrefixStrategy("messages.", KeyStrategy.APPEND).build().rules();
		var initial = graph.cloneState(Map.of()).registerKeyStrategyRules(rules)
			.registerKeyAndStrategy("messages.a", KeyStrategy.REPLACE);
		var result = graph.invoke(initial, RunnableConfig.builder().build()).orElseThrow();
		assertEquals(List.of("second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void incomingFallbackDoesNotOverrideAnExactGraphStrategy() throws Exception {
		var origin = twoStepGraph(KeyStrategy.builder().build())
			.compile(CompileConfig.builder().untrackedCheckpointKeys("messages.a").build());
		var graph = twoStepGraph(KeyStrategy.builder().addStrategy("messages.a", KeyStrategy.APPEND).build()).compile();
		var result = graph.invoke(origin.cloneState(Map.of()), RunnableConfig.builder().build()).orElseThrow();
		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
	}

	@Test
	void invocationRuleBeatsAnUntrackedFallbackButNotAnExplicitStrategy() throws Exception {
		var factory = KeyStrategy.builder().addPrefixStrategy("messages.", KeyStrategy.APPEND).build();
		var initial = OverAllStateBuilder.builder().withKeyStrategyRules(factory.rules()).build();
		var config = CompileConfig.builder().untrackedCheckpointKeys("messages.a").build();
		var graph = twoStepGraph(KeyStrategy.builder().build()).compile(config);
		var result = graph.invoke(initial, RunnableConfig.builder().build()).orElseThrow();
		assertEquals(List.of("first", "second"), result.value("messages.a").orElseThrow());
		result.updateState(Map.of("messages.a", List.of("third")));
		assertEquals(List.of("first", "second", "third"), result.value("messages.a").orElseThrow());
		assertEquals(List.of("second"), graph.invoke(Map.of()).orElseThrow().value("messages.a").orElseThrow());

		var explicit = KeyStrategy.builder().addStrategy("messages.a", KeyStrategy.REPLACE).build();
		var exact = twoStepGraph(explicit).compile(config).invoke(initial, RunnableConfig.builder().build());
		assertEquals(List.of("second"), exact.orElseThrow().value("messages.a").orElseThrow());
	}

	@Test
	void sendInputsReplaceParentValuesButBranchWritesStillUseRules() throws Exception {
		var factory = KeyStrategy.builder().addPrefixStrategy("messages.", KeyStrategy.APPEND).build();
		AsyncMultiCommandAction dispatch = (state, config) -> completedFuture(MultiCommand.dispatch(
				List.of(new Send("worker", Map.of("messages.a", List.of("branch")))), Map.of()));
		var graph = new StateGraph(factory)
			.addNode("dispatch", dispatch, Map.of("worker", "worker"))
			.addNode("worker", node_async(state -> Map.of("seen", state.value("messages.a").orElseThrow(),
					"messages.a", List.of("written"))))
			.addEdge(START, "dispatch")
			.addEdge("worker", END)
			.compile();
		var result = graph.invoke(Map.of("messages.a", List.of("parent"))).orElseThrow();
		assertEquals(List.of("branch"), result.value("seen").orElseThrow());
		assertEquals(List.of("parent", "written"), result.value("messages.a").orElseThrow());
	}

	@Test
	void invocationExactOverrideAlsoAppliesToCheckpointInputs() throws Exception {
		var factory = KeyStrategy.builder().addPrefixStrategy("messages.", KeyStrategy.APPEND).build();
		var saver = SaverConfig.builder().register(MemorySaver.builder().build()).build();
		var graph = new StateGraph(factory)
			.addNode("read", node_async(state -> Map.of("seen", state.value("messages.a").orElseThrow())))
			.addEdge(START, "read").addEdge("read", END)
			.compile(CompileConfig.builder().saverConfig(saver).build());
		var config = RunnableConfig.builder().threadId("override").build();
		graph.invoke(Map.of("messages.a", List.of("old")), config);
		var input = OverAllStateBuilder.builder().withKeyStrategy("messages.a", KeyStrategy.REPLACE)
			.putData("messages.a", List.of("new")).build();
		var result = graph.invoke(input, config).orElseThrow();
		assertEquals(List.of("new"), result.value("seen").orElseThrow());
		result.updateState(Map.of("messages.a", List.of("last")));
		assertEquals(List.of("last"), result.value("messages.a").orElseThrow());
	}

	private static StateGraph twoStepGraph(KeyStrategyFactory factory) throws Exception {
		return new StateGraph(factory).addNode("first", node_async(state -> Map.of("messages.a", List.of("first"))))
			.addNode("second", node_async(state -> Map.of("messages.a", List.of("second"))))
			.addEdge(START, "first")
			.addEdge("first", "second")
			.addEdge("second", END);
	}

}
