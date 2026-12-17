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

import com.alibaba.cloud.ai.graph.action.AsyncEdgeAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.file.FileSystemSaver;
import com.alibaba.cloud.ai.graph.exception.SubGraphInterruptionException;
import com.alibaba.cloud.ai.graph.state.RemoveByValue;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.AdditionalAnswers;
import org.mockito.Mockito;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static com.alibaba.cloud.ai.graph.utils.CollectionsUtils.mergeMap;
import static java.lang.String.format;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class CompiledSubGraphTest {
	@Test
	void recoversChildRequestFromParentAfterRestart(@TempDir Path folder) throws Exception {
		var run = RunnableConfig.builder().threadId("parent").build();
		var starts = new AtomicInteger();
		var graph = parentWithPausedChild(folder, starts);
		var result = graph.invokeAndGetResponse(Map.of(), run).resultValue().orElseThrow();
		var pause = assertInstanceOf(InterruptionMetadata.class, result);
		assertEquals("request-1", pause.interruptionId().orElseThrow());

		var restarted = parentWithPausedChild(folder, starts);
		var pending = restarted.getPendingInterruption(run).orElseThrow();
		assertEquals(pause.interruptionId(), pending.interruptionId());
		assertFalse(pending.state().data().containsKey("private"));
		assertTrue(pending.metadata("temporary").isEmpty());
		assertEquals("review", pending.metadata("purpose").orElseThrow());
		assertThrows(IllegalArgumentException.class, () -> restarted.invoke(Map.of(), run.withResumeIfPending("other")));
		var resumed = restarted.invoke(Map.of(), run.withResumeIfPending("request-1")).orElseThrow();
		assertEquals("done", resumed.value("answer").orElseThrow());
		assertFalse(resumed.data().containsKey("private"));
		assertTrue(restarted.getPendingInterruption(run).isEmpty());
		assertEquals(1, starts.get());
	}

	@Test
	void newTurnCannotReplacePendingChildRequest(@TempDir Path folder) throws Exception {
		var run = RunnableConfig.builder().threadId("parent").build();
		var starts = new AtomicInteger();
		var graph = parentWithPausedChild(folder, starts);
		graph.invokeAndGetResponse(Map.of(), run);
		assertThrows(IllegalStateException.class, () -> graph.invoke(Map.of("new", true), run));
		assertEquals(1, starts.get());
	}

	@Test
	void anonymousBreakpointReplacesPreviousChildRequest() throws Exception {
		var compile = CompileConfig.builder().saverConfig(SaverConfig.builder().register(new MemorySaver()).build()).build();
		var child = new StateGraph().addNode("ask", node_async(state -> {
			if (state.value("asked").isEmpty()) {
				return new NodePause(InterruptionMetadata.builder("ask", state).interruptionId("one").build())
					.withUpdates(Map.of("asked", true));
			}
			return Map.of("answer", "yes");
		})).addNode("finish", node_async(state -> Map.of("finished", true)))
			.addEdge(START, "ask").addEdge("ask", "finish").addEdge("finish", END)
			.compile(CompileConfig.builder(compile).interruptBefore("finish").build());
		var graph = new StateGraph().addNode("child", child).addEdge(START, "child").addEdge("child", END).compile(compile);
		var run = RunnableConfig.builder().threadId("two-pauses").build();
		graph.invokeAndGetResponse(Map.of(), run);
		assertEquals("one", graph.getPendingInterruption(run).orElseThrow().interruptionId().orElseThrow());
		var next = graph.invokeAndGetResponse(Map.of(), run.withResumeIfPending("one")).resultValue().orElseThrow();
		assertTrue(assertInstanceOf(InterruptionMetadata.class, next).interruptionId().isEmpty());
		assertTrue(graph.getPendingInterruption(run).isEmpty());
		assertEquals(true, graph.invoke(Map.of(), run.withResume()).orElseThrow().value("finished").orElseThrow());
	}

	@Test
	void childApprovalsRemainIndividuallyResumableWithoutPublishingBranchState() throws Exception {
		var compile = CompileConfig.builder().saverConfig(SaverConfig.builder().register(new MemorySaver()).build()).build();
		var child = new StateGraph().addNode("prepare", node_async(state -> Map.of("private", "child-only")))
			.addEdge(START, "prepare");
		for (String branch : List.of("left", "right")) {
			child.addNode(branch, node_async(state -> {
				if (state.value("waiting").isEmpty()) {
					var request = InterruptionMetadata.builder(branch, state).interruptionId(branch).build();
					return new NodePause(request).withUpdates(Map.of("waiting", true));
				}
				return Map.of(branch, "done");
			})).addEdge("prepare", branch).addEdge(branch, END);
		}
		var graph = new StateGraph().addNode("child", child.compile(compile), Set.of("input"), Set.of("left", "right"))
			.addEdge(START, "child").addEdge("child", END).compile(compile);
		var run = RunnableConfig.builder().threadId("parallel-child").build();
		graph.invokeAndGetResponse(Map.of(), run);
		var pending = graph.getPendingInterruption(run).orElseThrow().pendingInterruptions();
		assertEquals(2, pending.size());
		assertTrue(pending.stream().noneMatch(request -> request.state().data().containsKey("private")));
		graph.invokeAndGetResponse(Map.of(), run.withResumeIfPending("right"));
		assertEquals("left", graph.getPendingInterruption(run).orElseThrow().interruptionId().orElseThrow());
		var result = graph.invoke(Map.of(), run.withResumeIfPending("left")).orElseThrow();
		assertEquals("done", result.value("left").orElseThrow());
		assertEquals("done", result.value("right").orElseThrow());
		assertTrue(graph.getPendingInterruption(run).isEmpty());
	}

	@Test
	void legacyParentStillResumesWhenTheChildUsesAnIndependentSaver(@TempDir Path folder) throws Exception {
		var parentSaver = FileSystemSaver.builder().targetFolder(folder).managedCheckpoints(false).build();
		var compile = CompileConfig.builder().saverConfig(SaverConfig.builder().register(parentSaver).build()).build();
		var childCompile = CompileConfig.builder().saverConfig(SaverConfig.builder().register(new MemorySaver()).build()).build();
		var child = new StateGraph().addNode("wait", node_async(state -> {
			if (state.value("waiting").isEmpty()) {
				return new NodePause(InterruptionMetadata.builder("wait", state).interruptionId("legacy").build())
					.withUpdates(Map.of("waiting", true));
			}
			return Map.of("done", true);
		})).addEdge(START, "wait").addEdge("wait", END).compile(childCompile);
		var graph = new StateGraph().addNode("child", child).addEdge(START, "child").addEdge("child", END).compile(compile);
		var run = RunnableConfig.builder().threadId("legacy-parent").build();
		var pause = graph.invokeAndGetResponse(Map.of(), run).resultValue().orElseThrow();
		assertInstanceOf(InterruptionMetadata.class, pause);
		assertEquals(true, graph.invoke(Map.of(), run.withResume()).orElseThrow().value("done").orElseThrow());
	}

	@Test
	void recoversUpdatedChildRequestWhenParentWriteFails(@TempDir Path folder) throws Exception {
		var run = RunnableConfig.builder().threadId("reapprove").build();
		var files = FileSystemSaver.builder().targetFolder(folder).maxCachedThreads(0).build();
		var parent = Mockito.mock(BaseCheckpointSaver.class, AdditionalAnswers.delegatesTo(files));
		var child = new StateGraph().addNode("ask", node_async(state -> {
			int step = state.<Integer>value("step").orElse(0);
			if (step == 2) {
				return Map.of("answer", "done");
			}
			var request = InterruptionMetadata.builder("ask", state).interruptionId(step == 0 ? "A" : "B").build();
			return new NodePause(request).withUpdates(Map.of("step", step + 1));
		})).addEdge(START, "ask").addEdge("ask", END)
			.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().register(new MemorySaver()).build()).build());
		var definition = new StateGraph().addNode("child", child).addEdge(START, "child").addEdge("child", END);
		var graph = definition.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().register(parent).build()).build());
		graph.invokeAndGetResponse(Map.of(), run);
		assertEquals("A", graph.getPendingInterruption(run).orElseThrow().interruptionId().orElseThrow());
		Mockito.doThrow(new IllegalStateException("parent write failed")).when(parent).put(Mockito.any(), Mockito.any());
		var error = assertThrows(IllegalStateException.class, () -> graph.invoke(Map.of(), run.withResumeIfPending("A")));
		assertEquals("parent write failed", error.getMessage());

		var reopened = FileSystemSaver.builder().targetFolder(folder).maxCachedThreads(0).build();
		var recovered = definition.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().register(reopened).build()).build());
		assertEquals("B", recovered.getPendingInterruption(run).orElseThrow().interruptionId().orElseThrow());
		assertThrows(IllegalStateException.class, () -> recovered.invoke(Map.of("new", true), run));
		assertThrows(IllegalArgumentException.class, () -> recovered.invoke(Map.of(), run.withResumeIfPending("A")));
		assertEquals("done", recovered.invoke(Map.of(), run.withResumeIfPending("B")).orElseThrow().value("answer").orElseThrow());
	}

	private CompiledGraph parentWithPausedChild(Path folder, AtomicInteger starts) throws Exception {
		var saver = FileSystemSaver.builder().targetFolder(folder).maxCachedThreads(0).build();
		var compile = CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build()).build();
		var child = new StateGraph()
			.addNode("prepare", node_async(state -> {
				starts.incrementAndGet();
				return Map.of("private", "prepared");
			}))
			.addNode("wait", node_async(state -> {
				if (state.value("waiting").isEmpty()) {
					var pause = InterruptionMetadata.builder("wait", state).interruptionId("request-1")
						.addMetadata("temporary", "transient").addMetadata("purpose", "review").build();
					return new NodePause(pause).withUpdates(Map.of("waiting", true));
				}
				assertEquals("prepared", state.value("private").orElseThrow());
				return Map.of("answer", "done");
			}))
			.addEdge(START, "prepare").addEdge("prepare", "wait").addEdge("wait", END)
			.compile(CompileConfig.builder(compile).untrackedCheckpointKeys("temporary").build());
		return new StateGraph().addNode("child", child, Set.of("input"), Set.of("answer"))
			.addEdge(START, "child").addEdge("child", END).compile(compile);
	}


	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void projectsCompiledSubgraphStateInSerialAndParallelRuns(boolean parallel) throws Exception {
		var child = new StateGraph(KeyStrategy.builder().addStrategy("items", new AppendStrategy())
				.addStrategy("privateList", new AppendStrategy()).build())
			.addNode("first", node_async(state -> {
				assertEquals("visible", state.value("request").orElseThrow());
				assertFalse(state.data().containsKey("private"));
				return Map.of("items", List.of(RemoveByValue.of("Aa"), "child"), "private", "child",
						"privateList", List.of("internal"), "delete", OverAllState.MARK_FOR_REMOVAL);
			}))
			.addNode("second", node_async(state -> Map.of("items", "child")))
			.addEdge(START, "first").addEdge("first", "second").addEdge("second", END).compile();

		var parent = new StateGraph().addNode("child", child, Set.of("request", "items"), Set.of("items", "delete"))
			.addNode("join", node_async(state -> Map.of()))
			.addEdge(START, "child").addEdge("child", "join").addEdge("join", END);
		if (parallel) {
			parent.addNode("sibling", node_async(state -> Map.of("sibling", "finished")))
				.addEdge(START, "sibling").addEdge("sibling", "join");
		}
		var graph = parent.compile();
		assertFalse(graph.getKeyStrategyMap().containsKey("privateList"));

		var result = graph.invoke(Map.of("request", "visible", "items", List.of("BB", "Aa"),
				"private", "parent", "delete", "parent")).orElseThrow().data();
		assertEquals(List.of("BB", "child", "child"), result.get("items"));
		assertEquals("parent", result.get("private"));
		assertFalse(result.containsKey("privateList"));
		assertFalse(result.containsKey("delete"));
		if (parallel) {
			assertEquals("finished", result.get("sibling"));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void resumesCompiledSubgraphFromItsCheckpointWithoutReplayingParentState(boolean projected, @TempDir Path folder)
			throws Exception {
		BaseCheckpointSaver saver = projected ? FileSystemSaver.builder().targetFolder(folder).maxCachedThreads(0).build()
				: MemorySaver.builder().build();
		var saverConfig = SaverConfig.builder().register(saver).build();
		var strategies = KeyStrategy.builder().addStrategy("items", new AppendStrategy()).build();
		var child = new StateGraph(strategies)
			.addNode("before", node_async(state -> Map.of("items", List.of(RemoveByValue.of("Aa"), "before"))))
			.addNode("after", node_async(state -> {
				assertEquals(List.of("BB", "before"), state.value("items").orElseThrow());
				return Map.of("items", "after");
			}))
			.addEdge(START, "before").addEdge("before", "after").addEdge("after", END)
			.compile(CompileConfig.builder().saverConfig(saverConfig).interruptAfter("before").build());
		var parent = new StateGraph(strategies);
		if (projected) {
			parent.addNode("child", child, Set.of("items"), Set.of("items"));
		}
		else {
			parent.addNode("child", child);
		}
		var graph = parent.addEdge(START, "child").addEdge("child", END)
			.compile(CompileConfig.builder().saverConfig(saverConfig).build());
		var config = RunnableConfig.builder().threadId("child-resume").build();

		assertInstanceOf(InterruptionMetadata.class,
				graph.invokeAndGetResponse(Map.of("items", List.of("BB", "Aa")), config).resultValue().orElseThrow());
		var result = graph.invoke(Map.of(), config.withResume()).orElseThrow();
		assertEquals(List.of("BB", "before", "after"), result.value("items").orElseThrow());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void startsCompiledSubgraphWhenParentWasInterruptedBeforeIt(boolean childUsesSaver) throws Exception {
		var saver = MemorySaver.builder().build();
		var saverConfig = SaverConfig.builder().register(saver).build();
		var executions = new AtomicInteger();
		var childConfig = CompileConfig.builder();
		if (childUsesSaver) {
			childConfig.saverConfig(saverConfig);
		}
		var child = new StateGraph()
			.addNode("execute", node_async(state -> Map.of("executions", executions.incrementAndGet(),
					"request", state.value("request").orElseThrow())))
			.addEdge(START, "execute").addEdge("execute", END).compile(childConfig.build());
		var graph = new StateGraph().addNode("child", child).addEdge(START, "child").addEdge("child", END)
			.compile(CompileConfig.builder().saverConfig(saverConfig).interruptBefore("child").build());
		var config = RunnableConfig.builder().threadId("start-child-after-parent-pause").build();

		for (int attempt = 1; attempt <= 2; attempt++) {
			assertInstanceOf(InterruptionMetadata.class,
					graph.invokeAndGetResponse(Map.of(), config).resultValue().orElseThrow());
			var updated = graph.updateState(config, Map.of("request", attempt));
			var result = graph.invoke(Map.of(), updated.withResume()).orElseThrow();
			assertEquals(attempt, result.value("executions").orElseThrow());
			assertEquals(attempt, result.value("request").orElseThrow());
		}
	}

	@Test
	void startsACompiledChildInsideAnInlineGraphWhenResumingBeforeIt() throws Exception {
		var child = new StateGraph().addNode("write", node_async(state -> Map.of("written", true)))
			.addEdge(START, "write").addEdge("write", END).compile();
		var inline = new StateGraph().addNode("child", child).addEdge(START, "child").addEdge("child", END);
		var saverConfig = SaverConfig.builder().register(MemorySaver.builder().build()).build();
		var graph = new StateGraph().addNode("inline", inline).addEdge(START, "inline").addEdge("inline", END)
			.compile(CompileConfig.builder().saverConfig(saverConfig).interruptBefore("inline").build());
		var config = RunnableConfig.builder().threadId("inline-child").build();

		assertInstanceOf(InterruptionMetadata.class,
				graph.invokeAndGetResponse(Map.of(), config).resultValue().orElseThrow());
		assertEquals(true, graph.invoke(Map.of(), config.withResume()).orElseThrow().value("written").orElseThrow());
	}

	@Test
	void startsTheNextVisitToAResumedSubgraphFromItsEntry() throws Exception {
		var saverConfig = SaverConfig.builder().register(MemorySaver.builder().build()).build();
		var starts = new AtomicInteger();
		var child = new StateGraph()
			.addNode("first", node_async(state -> Map.of("starts", starts.incrementAndGet())))
			.addNode("last", node_async(state -> Map.of()))
			.addEdge(START, "first").addEdge("first", "last").addEdge("last", END)
			.compile(CompileConfig.builder().saverConfig(saverConfig).interruptAfter("first").build());
		var parent = new StateGraph().addNode("child", child).addEdge(START, "child")
			.addConditionalEdges("child", AsyncEdgeAction.edge_async(state -> "again"),
					Map.of("again", "child", "done", END))
			.compile(CompileConfig.builder().saverConfig(saverConfig).build());
		var config = RunnableConfig.builder().threadId("child-loop").build();

		assertInstanceOf(InterruptionMetadata.class,
				parent.invokeAndGetResponse(Map.of(), config).resultValue().orElseThrow());
		assertInstanceOf(InterruptionMetadata.class,
				parent.invokeAndGetResponse(Map.of(), config.withResume()).resultValue().orElseThrow());
		assertEquals(2, starts.get());
	}

	private static KeyStrategyFactory getStrategyFactory() {
		return KeyStrategy.builder()
			.addStrategy("newAttribute", new ReplaceStrategy())
			.addStrategy("messages", new AppendStrategy(false))
				.addStrategy("resume_subgraph", new ReplaceStrategy())
			.build();
	}

	private AsyncNodeAction _makeNode(String withMessage) {
		return node_async(state -> Map.of("messages", format("[%s]", withMessage)));
	}

	private AsyncNodeAction _makeNodeAndCheckState(String withMessage, String attributeKey) {
		return node_async(state -> {
			var attributeValue = state.value(attributeKey).orElse("");

			return Map.of("messages", format("[%s]", withMessage + attributeValue));

		}

		);
	}

	private AsyncNodeAction _makeSubgraphNode(String parentNodeId, CompiledGraph subGraph) {
		final var runnableConfig = RunnableConfig.builder().threadId(format("%s_subgraph", parentNodeId)).build();
		return node_async(state -> {
			RunnableConfig resumeConfig = null;
			if (state.value("resume_subgraph", Boolean.class).orElse(false)) {
				resumeConfig = runnableConfig.withResume();
			}

			var output = subGraph.streamFromInitialNode(state, resumeConfig != null ? resumeConfig : runnableConfig)
				.last()
				.block();

			if (!output.isEND()) {
				throw new SubGraphInterruptionException(parentNodeId, output.node(),
						mergeMap(output.state().data(), Map.of("resume_subgraph", true)));
			}

			return Map.of();
		});
	}

	private CompiledGraph subGraph(BaseCheckpointSaver saver) throws Exception {

		var compileConfig = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.interruptAfter("NODE3.2")
			.build();

		return new StateGraph(getStrategyFactory()).addEdge(START, "NODE3.1")
			.addNode("NODE3.1", _makeNode("NODE3.1"))
			.addNode("NODE3.2", _makeNode("NODE3.2"))
			.addNode("NODE3.3", _makeNode("NODE3.3"))
			.addNode("NODE3.4", _makeNodeAndCheckState("NODE3.4", "newAttribute"))
			.addEdge("NODE3.1", "NODE3.2")
			.addEdge("NODE3.2", "NODE3.3")
			.addEdge("NODE3.3", "NODE3.4")
			.addEdge("NODE3.4", END)
			.compile(compileConfig);
	}

	@Test
	public void testCompiledSubgraphReceivesParentContext() throws Exception {
		var subGraph = new StateGraph(getStrategyFactory())
			.addNode("child", AsyncNodeActionWithConfig.node_async((state, config) -> {
				config.context().put("child-only", "should-not-leak");
				return Map.of("messages", "child:" + config.context().get("request-id"));
			}))
			.addEdge(START, "child")
			.addEdge("child", END)
			.compile();

		var parentGraph = new StateGraph(getStrategyFactory())
			.addNode("parent", AsyncNodeActionWithConfig.node_async((state, config) -> {
				config.context().put("request-id", "context-value");
				return Map.of("messages", "parent");
			}))
			.addNode("subgraph", subGraph)
			.addNode("after", AsyncNodeActionWithConfig.node_async((state, config) -> Map.of("messages",
					"after:" + config.context().containsKey("child-only"))))
			.addEdge(START, "parent")
			.addEdge("parent", "subgraph")
			.addEdge("subgraph", "after")
			.addEdge("after", END)
			.compile();

		var output = parentGraph.invoke(Map.of(), RunnableConfig.builder().build()).orElseThrow();

		assertIterableEquals(List.of("parent", "child:context-value", "after:false"),
				output.value("messages", List.class).orElseThrow());
	}

	@Test
	public void testCompileSubGraphWithInterruptionUsingException() throws Exception {

		var saver = MemorySaver.builder().build();

		var compileConfig = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.build();

		var subGraph = subGraph(saver); // create subgraph

		var parentGraph = new StateGraph(getStrategyFactory()).addEdge(START, "NODE1")
			.addNode("NODE1", _makeNode("NODE1"))
			.addNode("NODE2", _makeNode("NODE2"))
			.addNode("NODE3", _makeSubgraphNode("NODE3", subGraph))
			.addNode("NODE4", _makeNode("NODE4"))
			.addNode("NODE5", _makeNode("NODE5"))
			.addEdge("NODE1", "NODE2")
			.addEdge("NODE2", "NODE3")
			.addEdge("NODE3", "NODE4")
			.addEdge("NODE4", "NODE5")
			.addEdge("NODE5", END)
			.compile(compileConfig);
		var runnableConfig = RunnableConfig.builder().build();
		RunnableConfig resumeConfig = null;
		Map<String, Object> input = Map.of();
		do {
			try {
				if (resumeConfig != null) {
					for (var output : parentGraph.stream(input, resumeConfig).toIterable()) {
						System.out.println("output: " + output);
					}
				} else {
					for (var output : parentGraph.stream(input, runnableConfig).toIterable()) {
						System.out.println("output: " + output);
					}
				}

				break;
			}
			catch (Exception ex) {
				var interruptException = SubGraphInterruptionException.from(ex);
				if (interruptException.isPresent()) {
					System.out.println("SubGraphInterruptionException: " + interruptException.get().getMessage());
					var interruptionState = interruptException.get().state();

					// ==== METHOD 1 =====
					// FIND NODE BEFORE SUBGRAPH AND RESUME
					/*
					 * StateSnapshot<?> lastNodeBeforeSubGraph =
					 * workflow.getStateHistory(runnableConfig).stream() .skip(1)
					 * .findFirst() .orElseThrow( () -> new
					 * IllegalStateException("lastNodeBeforeSubGraph is null")); var
					 * nodeBeforeSubgraph = lastNodeBeforeSubGraph.node(); runnableConfig
					 * = workflow.updateState( lastNodeBeforeSubGraph.config(),
					 * interruptionState );
					 */

					// ===== METHOD 2 =======
					// UPDATE STATE ASSUMING TO BE ON NODE BEFORE SUBGRAPH ('NODE2') AND
					// RESUME
					var nodeBeforeSubgraph = "NODE2";
					runnableConfig = parentGraph.updateState(runnableConfig, interruptionState, nodeBeforeSubgraph);
					resumeConfig = runnableConfig.withResume();
					input = null;

					System.out.println("RESUME GRAPH FROM END OF NODE: " + nodeBeforeSubgraph);
					continue;
				}

				throw ex;
			}
		}
		while (true);

	}

	@Test
	public void testCompileSubGraphWithInterruptionSharingSaver() throws Exception {

		var saver = MemorySaver.builder().build();

		var compileConfig = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.build();

		var subGraph = subGraph(saver); // create subgraph

		var parentGraph = new StateGraph(getStrategyFactory()).addEdge(START, "NODE1")
			.addNode("NODE1", _makeNode("NODE1"))
			.addNode("NODE2", _makeNode("NODE2"))
			.addNode("NODE3", subGraph)
			.addNode("NODE4", _makeNode("NODE4"))
			.addNode("NODE5", _makeNodeAndCheckState("NODE5", "newAttribute"))
			.addEdge("NODE1", "NODE2")
			.addEdge("NODE2", "NODE3")
			.addEdge("NODE3", "NODE4")
			.addEdge("NODE4", "NODE5")
			.addEdge("NODE5", END)
			.compile(compileConfig);

		var runnableConfig = RunnableConfig.builder().threadId("1").build();

		Map<String, Object> input = Map.of();

		var results = parentGraph.stream(input, runnableConfig).collectList().block();
		var output = results.stream().peek(out -> System.out.println("output: " + out)).reduce((a, b) -> b);

		assertTrue(output.isPresent());

		assertFalse(output.get().isEND());
		assertInstanceOf(NodeOutput.class, output.get());

		// var iteratorResult = AsyncGenerator.resultValue(results.iterator());
		//
		// assertTrue(iteratorResult.isPresent());
		// assertInstanceOf(InterruptionMetadata.class, iteratorResult.get());

		runnableConfig = parentGraph.updateState(runnableConfig, Map.of("newAttribute", "<myNewValue>"));

		input = null;

		RunnableConfig resumeConfig = runnableConfig.withResume();

		results = parentGraph.stream(input, resumeConfig).collectList().block();
		output = results.stream().peek(out -> System.out.println("output: " + out)).reduce((a, b) -> b);

		assertTrue(output.isPresent());
		assertTrue(output.get().isEND());

		assertIterableEquals(List.of("[NODE1]", "[NODE2]", "[NODE3.1]", "[NODE3.2]", "[NODE3.3]",
				"[NODE3.4<myNewValue>]", "[NODE4]", "[NODE5<myNewValue>]"),
				output.get().state().value("messages", List.class).get());
	}

	@Test
	public void testCompileSubGraphWithInterruptionWithDifferentSaver() throws Exception {

		var parentSaver = MemorySaver.builder().build();

		BaseCheckpointSaver childSaver = MemorySaver.builder().build();
		var subGraph = subGraph(childSaver); // create subgraph

		var compileConfig = CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(parentSaver).build())
			.build();

		var parentGraph = new StateGraph(getStrategyFactory()).addEdge(START, "NODE1")
			.addNode("NODE1", _makeNode("NODE1"))
			.addNode("NODE2", _makeNode("NODE2"))
			.addNode("NODE3", subGraph)
			.addNode("NODE4", _makeNodeAndCheckState("NODE4", "newAttribute"))
			.addNode("NODE5", _makeNode("NODE5"))
			.addEdge("NODE1", "NODE2")
			.addEdge("NODE2", "NODE3")
			.addEdge("NODE3", "NODE4")
			.addEdge("NODE4", "NODE5")
			.addEdge("NODE5", END)
			.compile(compileConfig);

		var runnableConfig = RunnableConfig.builder().build();

		Map<String, Object> input = Map.of();

		var results = parentGraph.stream(input, runnableConfig).collectList().block();
		var output = results.stream().peek(out -> System.out.println("output: " + out)).reduce((a, b) -> b);

		assertTrue(output.isPresent());

		assertFalse(output.get().isEND());
		assertInstanceOf(NodeOutput.class, output.get());

		// var iteratorResult = AsyncGenerator.resultValue(results.iterator());
		//
		// assertTrue(iteratorResult.isPresent());
		// assertInstanceOf(InterruptionMetadata.class, iteratorResult.get());

		runnableConfig = parentGraph.updateState(runnableConfig, Map.of("newAttribute", "<myNewValue>"));

		input = null;

		RunnableConfig resumeConfig = runnableConfig.withResume();
		results = parentGraph.stream(input, resumeConfig).collectList().block();
		output = results.stream().peek(out -> System.out.println("output: " + out)).reduce((a, b) -> b);

		assertTrue(output.isPresent());
		assertTrue(output.get().isEND());

		assertIterableEquals(List.of("[NODE1]", "[NODE2]", "[NODE3.1]", "[NODE3.2]", "[NODE3.3]",
				"[NODE3.4<myNewValue>]", "[NODE4<myNewValue>]", "[NODE5]"),
				output.get().state().value("messages", List.class).get());
	}

	@Test
	public void testNestedCompiledSubgraphFormIssue216() throws Exception {

		var subSubGraph = new StateGraph(getStrategyFactory()).addNode("foo1", _makeNode("foo1"))
			.addNode("foo2", _makeNode("foo2"))
			.addNode("foo3", _makeNode("foo3"))
			.addEdge(StateGraph.START, "foo1")
			.addEdge("foo1", "foo2")
			.addEdge("foo2", "foo3")
			.addEdge("foo3", StateGraph.END)
			.compile();

		var subGraph = new StateGraph(getStrategyFactory()).addNode("bar1", _makeNode("bar1"))
			.addNode("subgraph2", subSubGraph)
			.addNode("bar2", _makeNode("bar2"))
			.addEdge(StateGraph.START, "bar1")
			.addEdge("bar1", "subgraph2")
			.addEdge("subgraph2", "bar2")
			.addEdge("bar2", StateGraph.END)
			.compile();

		var stateGraph = new StateGraph(getStrategyFactory()).addNode("main1", _makeNode("main1"))
			.addNode("subgraph1", subGraph)
			.addNode("main2", _makeNode("main2"))
			.addEdge(StateGraph.START, "main1")
			.addEdge("main1", "subgraph1")
			.addEdge("subgraph1", "main2")
			.addEdge("main2", StateGraph.END)
			.compile();

		var runnableConfig = RunnableConfig.builder().build();

		Map<String, Object> input = Map.of();

		var results = stateGraph.stream(input, runnableConfig).collectList().block();
		var output = results.stream().peek(out -> System.out.println("output: " + out)).reduce((a, b) -> b);

	}

}
