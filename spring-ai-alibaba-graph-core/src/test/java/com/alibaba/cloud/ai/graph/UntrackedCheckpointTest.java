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
package com.alibaba.cloud.ai.graph;

import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.MultiCommand;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.action.Send;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncMultiCommandAction.node_async;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UntrackedCheckpointTest {

	static final String TEMPORARY = "runtimeHandle";

	private static final Duration TIMEOUT = Duration.ofSeconds(20);

	@Test
	void serialPauseAndResumeWithMemorySaver() throws Exception {
		var config = memoryConfig();
		verifySerialPause(config, config);
	}

	@Test
	void parallelPauseDoesNotRerunCompletedMemoryTasks() throws Exception {
		var config = memoryConfig();
		verifyParallelPause(config, config);
	}

	@Test
	void resumedAndForkedMemoryPathReceivesAnUntrackedInput() throws Exception {
		var config = memoryConfig();
		verifyForkedPath(config, config);
	}

	@Test
	void mappedChildResumeReceivesTheResuppliedValueWithoutReapplyingDurableInputs() throws Exception {
		var base = memoryConfig();
		var parentConfig = untracked(base, true);
		var initial = new RuntimeValue();
		var resumed = new RuntimeValue();
		var preparations = new AtomicInteger();
		var childConfig = CompileConfig.builder(base).taskCheckpoints(true).untrackedCheckpointKeys("childHandle")
				.interruptBefore("finish").build();
		var child = new StateGraph(() -> Map.of("items", new AppendStrategy()))
			.addNode("prepare", (state, run) -> {
				assertSame(initial, state.value("childHandle").orElseThrow());
				preparations.incrementAndGet();
				return completedFuture(Map.of("items", "prepared"));
			})
			.addNode("finish", (state, run) -> {
				assertSame(resumed, state.value("childHandle").orElseThrow());
				return completedFuture(Map.of("result", state.value("items").orElseThrow()));
			})
			.addEdge(START, "prepare").addEdge("prepare", "finish").addEdge("finish", END).compile(childConfig);
		var definition = new StateGraph(() -> Map.of("items", new AppendStrategy()))
			.addNode("child", child, state -> Map.of("items", state.value("items").orElseThrow(),
					"childHandle", state.value(TEMPORARY).orElseThrow()),
				write -> write.containsKey("result") ? Map.of("result", write.get("result")) : Map.of())
			.addEdge(START, "child").addEdge("child", END);
		var thread = thread();
		assertInstanceOf(InterruptionMetadata.class, definition.compile(parentConfig)
			.stream(Map.of("items", List.of("input"), TEMPORARY, initial), thread).blockLast(TIMEOUT));
		var restarted = definition.compile(untracked(base, false));
		var fork = restarted.forkState(restarted.getState(thread).config(), Map.of(), null);
		var last = restarted.stream(Map.of(TEMPORARY, resumed), fork.withResume()).blockLast(TIMEOUT);
		assertEquals(List.of("input", "prepared"), last.state().value("result").orElseThrow());
		assertEquals(1, preparations.get());
		assertNeverSerialized(initial);
		assertNeverSerialized(resumed);
	}

	static void verifyForkedPath(CompileConfig first, CompileConfig second) throws Exception {
		var initial = new RuntimeValue();
		var resupplied = new RuntimeValue();
		var forkInput = new RuntimeValue();
		var preparations = new AtomicInteger();
		var siblings = new AtomicInteger();
		var definition = new StateGraph()
			.addNode("prepare", (state, run) -> {
				assertSame(initial, state.value(TEMPORARY).orElseThrow());
				preparations.incrementAndGet();
				return completedFuture(Map.of("prepared", true));
			})
			.addNode("pause", (state, run) -> {
				if (state.value("paused").isEmpty()) {
					return completedFuture(new NodePause(InterruptionMetadata.builder("pause", state)
						.interruptionId("path-approval").build()).withUpdates(Map.of("paused", true)));
				}
				var input = state.value(TEMPORARY).orElseThrow();
				assertTrue(input == resupplied || input == forkInput);
				return completedFuture(Map.of("childSaw", input == resupplied ? "resupplied" : "forked"));
			})
			.addNode("sibling", (state, run) -> {
				siblings.incrementAndGet();
				return completedFuture(Map.of("siblingDone", true));
			})
			.addNode("join", (state, run) -> completedFuture(Map.of("joined", true)))
			.addEdge(START, "prepare").addEdge(START, "sibling").addEdge("prepare", "pause")
			.addEdge("pause", "join").addEdge("sibling", "join").addEdge("join", END);
		var thread = thread();
		var opened = definition.compile(untracked(first, true));
		var pause = assertInstanceOf(InterruptionMetadata.class,
			opened.stream(Map.of(TEMPORARY, initial), thread).blockLast(TIMEOUT));
		var restarted = definition.compile(untracked(second, false));
		var paused = restarted.getState(thread).config();
		assertEquals(pause.interruptionId(), restarted.getPendingInterruption(thread).orElseThrow().interruptionId());
		var firstFork = restarted.forkState(paused, Map.of(), null);
		var result = restarted.stream(Map.of(TEMPORARY, resupplied),
				RunnableConfig.builder(firstFork).addHumanFeedback(pause).build()).blockLast(TIMEOUT);
		assertEquals("resupplied", result.state().value("childSaw").orElseThrow());
		assertEquals(true, result.state().value("siblingDone").orElseThrow());

		var fork = restarted.forkState(paused, Map.of("forked", true), null);
		var forked = restarted.stream(Map.of(TEMPORARY, forkInput),
				RunnableConfig.builder(fork).addHumanFeedback(pause).build()).blockLast(TIMEOUT);
		assertEquals("forked", forked.state().value("childSaw").orElseThrow());
		assertEquals(true, forked.state().value("siblingDone").orElseThrow());
		assertEquals(1, preparations.get());
		assertEquals(1, siblings.get());
		assertCheckpointOmission(saver(second), thread);
		assertNeverSerialized(initial);
		assertNeverSerialized(resupplied);
		assertNeverSerialized(forkInput);
	}

	@Test
	void memorySaverRejectsUntrackedSendInputsWhenPersistingDispatch() throws Exception {
		verifySends(memoryConfig());
	}

	@Test
	void untrackedKeysAreOptInAndOldMemoryCheckpointsStayIntact() throws Exception {
		var base = memoryConfig();
		var definition = new StateGraph().addEdge(START, END);
		var thread = thread();
		var ordinary = definition.compile(base);
		ordinary.invoke(Map.of(TEMPORARY, "old durable value"), thread);
		var head = ordinary.getState(thread).config();
		assertEquals("old durable value", ordinary.getState(head).state().value(TEMPORARY).orElseThrow());

		var untracked = definition.compile(untracked(base, false));
		assertFalse(untracked.getState(head).state().data().containsKey(TEMPORARY));
		assertFalse(untracked.getStateHistory(thread).stream()
			.anyMatch(snapshot -> snapshot.state().data().containsKey(TEMPORARY)));
		assertEquals("old durable value", saver(base).get(head).orElseThrow().getState().get(TEMPORARY));
		assertThrows(IllegalStateException.class, () -> CompileConfig.builder(base)
			.externalizeCheckpointKeys(TEMPORARY).untrackedCheckpointKeys(TEMPORARY).build());
	}

	@Test
	void resumeFromAnEmptyCheckpointAcceptsAnUntrackedInputInOverAllState() throws Exception {
		var base = memoryConfig();
		var ephemeral = new RuntimeValue();
		var definition = new StateGraph()
			.addNode("read", (state, run) -> {
				assertSame(ephemeral, state.value(TEMPORARY).orElseThrow());
				return completedFuture(Map.of("resumed", true));
			})
			.addEdge(START, "read").addEdge("read", END);
		var thread = thread();
		saver(base).put(thread, Checkpoint.builder().nodeId(START).nextNodeId("read").state(Map.of()).build());
		var graph = definition.compile(untracked(base, false));
		var result = graph.streamFromInitialNode(new OverAllState(Map.of(TEMPORARY, ephemeral)), thread.withResume())
			.blockLast(TIMEOUT);
		assertEquals(true, result.state().value("resumed").orElseThrow());
		assertCheckpointOmission(saver(base), thread);
		assertNeverSerialized(ephemeral);
	}

	static void verifySerialPause(CompileConfig base, CompileConfig restart) throws Exception {
		var first = new RuntimeValue();
		var pauseValue = new RuntimeValue();
		var resumedValue = new RuntimeValue();
		var definition = new StateGraph()
			.addNode("prepare", (state, run) -> {
				assertSame(first, state.value(TEMPORARY).orElseThrow());
				return completedFuture(Map.of("prepared", true));
			})
			.addNode("pause", (state, run) -> {
				if (state.value("paused").isEmpty()) {
					assertSame(first, state.value(TEMPORARY).orElseThrow());
					var child = InterruptionMetadata.builder("child", state).addMetadata(TEMPORARY, first).build();
					var request = InterruptionMetadata.builder("pause", state).interruptionId("serial-request")
						.addMetadata(TEMPORARY, first).pendingInterruptions(List.of(child)).build();
					return completedFuture(new NodePause(request)
						.withUpdates(Map.of("paused", true, TEMPORARY, pauseValue)));
				}
				assertSame(resumedValue, state.value(TEMPORARY).orElseThrow());
				return completedFuture(Map.of("finished", true));
			})
			.addEdge(START, "prepare").addEdge("prepare", "pause").addEdge("pause", END);
		var thread = thread();
		var config = untracked(base, true);
		var graph = definition.compile(config);
		var pause = assertInstanceOf(InterruptionMetadata.class,
				graph.stream(Map.of(TEMPORARY, first), thread).blockLast(TIMEOUT));
		assertSame(pauseValue, pause.state().value(TEMPORARY).orElseThrow());
		assertSame(first, pause.metadata(TEMPORARY).orElseThrow());
		assertCheckpointOmission(saver(base), thread);

		var cold = definition.compile(untracked(restart, true));
		assertTrue(cold.getState(thread).state().value(TEMPORARY).isEmpty());
		var pending = cold.getPendingInterruption(thread).orElseThrow();
		assertTrue(pending.state().value(TEMPORARY).isEmpty());
		assertTrue(pending.metadata(TEMPORARY).isEmpty());
		assertTrue(pending.pendingInterruptions().get(0).state().value(TEMPORARY).isEmpty());
		assertTrue(pending.pendingInterruptions().get(0).metadata(TEMPORARY).isEmpty());
		var output = cold.stream(Map.of(TEMPORARY, resumedValue),
				RunnableConfig.builder(thread).addHumanFeedback(pending).build()).blockLast(TIMEOUT);
		assertEquals(true, output.state().value("finished").orElseThrow());
		assertSame(resumedValue, output.state().value(TEMPORARY).orElseThrow());
		assertCheckpointOmission(saver(base), thread);
		assertNeverSerialized(first, pauseValue, resumedValue);
	}

	static void verifyParallelPause(CompileConfig base, CompileConfig restart) throws Exception {
		var first = new RuntimeValue();
		var fromCompleted = new RuntimeValue();
		var fromPaused = new RuntimeValue();
		var resumed = new RuntimeValue();
		var routes = new AtomicInteger();
		var completedWithOutput = new AtomicInteger();
		var completedWithOnlyUntracked = new AtomicInteger();
		var definition = new StateGraph(() -> Map.of("results", new AppendStrategy()))
			.addNode("route", node_async((state, run) -> {
				routes.incrementAndGet();
				return MultiCommand.dispatch(List.of(new Send("worker"), new Send("completed"), new Send("untracked")),
						Map.of());
			}), Map.of("worker", "worker", "completed", "completed", "untracked", "untracked"))
			.addNode("worker", (state, run) -> {
				if (state.value("taskPaused").isEmpty()) {
					assertSame(first, state.value(TEMPORARY).orElseThrow());
					var request = InterruptionMetadata.builder("worker", state).addMetadata(TEMPORARY, first).build();
					return completedFuture(new NodePause(request).withUpdates(Map.of("taskPaused", true, TEMPORARY, fromPaused)));
				}
				assertSame(resumed, state.value(TEMPORARY).orElseThrow());
				return completedFuture(Map.of("results", "resumed"));
			})
			.addNode("completed", (state, run) -> {
				completedWithOutput.incrementAndGet();
				return completedFuture(Map.of("results", "completed"));
			})
			.addNode("untracked", (state, run) -> {
				completedWithOnlyUntracked.incrementAndGet();
				assertSame(first, state.value(TEMPORARY).orElseThrow());
				return completedFuture(Map.of(TEMPORARY, fromCompleted));
			})
			.addEdge(START, "route").addEdge("worker", END).addEdge("completed", END).addEdge("untracked", END);
		for (boolean taskCheckpoints : List.of(true, false)) {
			var thread = thread();
			var config = untracked(base, taskCheckpoints);
			var graph = definition.compile(config);
			var pause = assertInstanceOf(InterruptionMetadata.class,
					graph.stream(Map.of(TEMPORARY, first), thread).blockLast(TIMEOUT));
			assertSame(first, pause.state().value(TEMPORARY).orElseThrow());
			assertCheckpointOmission(saver(base), thread);

			var cold = definition.compile(untracked(restart, taskCheckpoints));
			assertTrue(cold.getState(thread).state().value(TEMPORARY).isEmpty());
			int expectedRuns = taskCheckpoints ? 1 : 2;
			var result = cold.stream(Map.of(TEMPORARY, resumed),
					RunnableConfig.builder(thread).addHumanFeedback(pause).build()).blockLast(TIMEOUT);
			assertEquals(List.of("resumed", "completed"), result.state().value("results").orElseThrow());
			assertSame(resumed, result.state().value(TEMPORARY).orElseThrow());
			assertEquals(expectedRuns, routes.get());
			assertEquals(expectedRuns, completedWithOutput.get());
			assertEquals(expectedRuns, completedWithOnlyUntracked.get());
			assertCheckpointOmission(saver(base), thread);
		}
		assertNeverSerialized(first, fromCompleted, fromPaused, resumed);
	}

	static void verifySends(CompileConfig base) throws Exception {
		var ephemeral = new RuntimeValue();
		var calls = new AtomicInteger();
		var definition = new StateGraph()
			.addNode("route", node_async((state, run) ->
					MultiCommand.dispatch(List.of(new Send("worker", Map.of(TEMPORARY, ephemeral))), Map.of())),
					Map.of("worker", "worker"))
			.addNode("worker", (state, run) -> {
				calls.incrementAndGet();
				assertSame(ephemeral, state.value(TEMPORARY).orElseThrow());
				return completedFuture(state.value("shouldPause").isPresent()
						? new NodePause(InterruptionMetadata.builder("worker", state).build()).withUpdates(Map.of())
						: Map.of("worked", true));
			})
			.addEdge(START, "route").addEdge("worker", END);

		var durable = definition.compile(untracked(base, true));
		var failed = assertThrows(IllegalArgumentException.class,
				() -> durable.stream(Map.of(), thread()).blockLast(TIMEOUT));
		assertSendError(failed);
		assertEquals(0, calls.get());

		var ordinary = definition.compile(untracked(base, false));
		var pausedThread = RunnableConfig.builder(thread())
			.defaultParallelAggregationStrategy(NodeAggregationStrategy.ANY_OF).build();
		var paused = assertThrows(IllegalArgumentException.class,
				() -> ordinary.stream(Map.of("shouldPause", true), pausedThread).blockLast(TIMEOUT));
		assertSendError(paused);
		assertCheckpointOmission(saver(base), pausedThread);

		var result = ordinary.stream(Map.of(), thread()).blockLast(TIMEOUT);
		assertEquals(true, result.state().value("worked").orElseThrow());
		assertEquals(2, calls.get());
		assertNeverSerialized(ephemeral);
	}

	private static void assertSendError(IllegalArgumentException failure) {
		assertTrue(failure.getMessage().contains("Send to node 'worker'"));
		assertTrue(failure.getMessage().contains("untracked checkpoint key '" + TEMPORARY + "'"));
	}

	private static CompileConfig memoryConfig() {
		return CompileConfig.builder().saverConfig(SaverConfig.builder().register(MemorySaver.builder().build()).build())
			.build();
	}

	private static CompileConfig untracked(CompileConfig base, boolean taskCheckpoints) {
		return CompileConfig.builder(base).taskCheckpoints(taskCheckpoints).untrackedCheckpointKeys(TEMPORARY).build();
	}

	private static BaseCheckpointSaver saver(CompileConfig base) {
		return base.checkpointSaver().orElseThrow();
	}

	private static RunnableConfig thread() {
		return RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build();
	}

	private static void assertCheckpointOmission(BaseCheckpointSaver saver, RunnableConfig thread) {
		var checkpoints = saver.list(thread);
		assertFalse(checkpoints.isEmpty());
		for (var checkpoint : checkpoints) {
			assertEquals("checkpoint-v1", checkpoint.stateForStorage().get("__spring_ai_alibaba_checkpoint_format__"));
			assertOmitted(checkpoint.stateForStorage());
		}
	}

	private static void assertOmitted(Object value) {
		if (value instanceof Map<?, ?> map) {
			assertFalse(map.containsKey(TEMPORARY));
			map.values().forEach(UntrackedCheckpointTest::assertOmitted);
		}
		else if (value instanceof List<?> list) {
			list.forEach(UntrackedCheckpointTest::assertOmitted);
		}
		assertFalse(value instanceof RuntimeValue || TEMPORARY.equals(value));
	}

	private static void assertNeverSerialized(RuntimeValue... values) {
		for (var value : values) {
			assertEquals(0, value.serializationAttempts.get());
		}
	}

	/** A process-local handle that trips if an object serializer attempts to inspect it. */
	static final class RuntimeValue {

		private final AtomicInteger serializationAttempts = new AtomicInteger();

		public String getUnserializable() {
			serializationAttempts.incrementAndGet();
			throw new IllegalStateException("Runtime handle cannot be serialized");
		}

	}

}
