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

import com.alibaba.cloud.ai.graph.action.AsyncCommandAction;
import com.alibaba.cloud.ai.graph.action.AsyncMultiCommandAction;
import com.alibaba.cloud.ai.graph.action.Command;
import com.alibaba.cloud.ai.graph.action.MultiCommand;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CommandNodePolicyTest {

	private static final NodeExecutionPolicy RETRY = new NodeExecutionPolicy(null, 2, Duration.ZERO,
			IllegalStateException.class::isInstance, false);

	private final RunnableConfig config = RunnableConfig.builder().threadId("command-policy").build();

	private final AtomicInteger workers = new AtomicInteger();

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void retriesTheDecisionWithOneTaskIdAndDispatchesOnce(boolean multi) throws Exception {
		var calls = new CopyOnWriteArrayList<RunnableConfig>();
		var events = new CopyOnWriteArrayList<TaskAttemptEvent>();
		var graph = route(multi, run -> {
			calls.add(run);
			return calls.size() == 1 ? failedFuture(new IllegalStateException("transient")) : completedFuture("ok");
		}).compile(CompileConfig.builder().nodePolicy("route", RETRY)
				.withLifecycleListener(new GraphLifecycleListener() {
					@Override
					public void onTaskAttempt(TaskAttemptEvent event, RunnableConfig run) {
						if ("route".equals(event.nodeId())) {
							events.add(event);
						}
					}
				}).build());

		var result = graph.invoke(Map.of(), config).orElseThrow();
		assertEquals(List.of(1, 2), calls.stream().map(run -> run.taskAttempt().orElseThrow()).toList());
		var taskId = calls.get(0).taskId().orElseThrow();
		assertEquals(taskId, calls.get(1).taskId().orElseThrow());
		assertTrue(events.stream().allMatch(event -> taskId.equals(event.taskId())));
		assertEquals(List.of(TaskAttemptEvent.Phase.STARTED, TaskAttemptEvent.Phase.FAILED,
				TaskAttemptEvent.Phase.STARTED, TaskAttemptEvent.Phase.RESULT_READY),
				events.stream().map(TaskAttemptEvent::phase).toList());
		assertEquals(1, workers.get());
		assertEquals(List.of("chosen", "ran"), result.value("log").orElseThrow());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void timesOutAnUnfinishedDecisionWithoutDispatching(boolean multi) throws Exception {
		var decision = new CompletableFuture<String>();
		var policy = new NodeExecutionPolicy(Duration.ofMillis(250), 1, Duration.ZERO, error -> false, false);
		var graph = route(multi, run -> decision).compile(CompileConfig.builder().nodePolicy("route", policy).build());
		var result = graph.graphResponseStream(Map.of(), config).last().toFuture();
		try {
			// A graph timeout produces an error response. A test timeout fails get() itself.
			var response = result.get(5, TimeUnit.SECONDS);
			assertTrue(response.isError());
			var failure = assertThrows(CompletionException.class, response.getOutput()::join);
			assertInstanceOf(TimeoutException.class, failure.getCause());
			decision.complete("ok");
			assertEquals(0, workers.get());
		}
		finally {
			result.cancel(true);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void doesNotRetryRouteMappingFailures(boolean multi) throws Exception {
		var calls = new AtomicInteger();
		var graph = route(multi, run -> {
			calls.incrementAndGet();
			return completedFuture("unknown");
		}).compile(CompileConfig.builder().nodePolicy("route",
				new NodeExecutionPolicy(null, 2, Duration.ZERO, error -> true, false)).build());

		assertTrue(graph.invokeAndGetResponse(Map.of(), config).isError());
		assertEquals(1, calls.get());
		assertEquals(0, workers.get());
	}

	@Test
	void aMissingMultiCommandFailsTheRun() throws Exception {
		AsyncMultiCommandAction route = (state, run) -> completedFuture(null);
		var graph = new StateGraph()
				.addNode("route", route, Map.of("ok", "worker"))
				.addNode("worker", (state, run) -> completedFuture(Map.of()))
				.addEdge(START, "route").addEdge("worker", END)
				.compile(CompileConfig.builder().nodePolicy("route", RETRY).build());

		assertTrue(graph.graphResponseStream(Map.of(), config).last().block(Duration.ofSeconds(5)).isError());
	}

	@Test
	void restoringADispatchDoesNotRepeatTheCommand() throws Exception {
		var decisions = new AtomicInteger();
		AsyncMultiCommandAction route = (state, run) -> {
			decisions.incrementAndGet();
			return completedFuture(new MultiCommand(List.of("ok")));
		};
		var graph = new StateGraph()
				.addNode("route", route, Map.of("ok", "worker"))
				.addNode("worker", (state, run) -> workers.incrementAndGet() == 1
						? failedFuture(new IllegalStateException("worker failed")) : completedFuture(Map.of()))
				.addEdge(START, "route").addEdge("worker", END)
				.compile(CompileConfig.builder().nodePolicy("route", RETRY).taskCheckpoints(true).build());

		assertTrue(graph.invokeAndGetResponse(Map.of(), config).isError());
		assertEquals(1, workers.get());
		assertFalse(graph.invokeAndGetResponse(Map.of(), config.withResume()).isError());
		assertEquals(2, workers.get());
		assertEquals(1, decisions.get());
	}

	@Test
	void keepsConditionalEdgesOutsideOrdinaryNodeRetries() throws Exception {
		var calls = new AtomicInteger();
		AsyncCommandAction edge = (state, run) -> {
			calls.incrementAndGet();
			return failedFuture(new IllegalStateException("edge failed"));
		};
		var graph = new StateGraph().addNode("work", (state, run) -> completedFuture(Map.of()))
				.addEdge(START, "work").addConditionalEdges("work", edge, Map.of("ok", END))
				.compile(CompileConfig.builder().nodePolicy("work", RETRY).build());

		assertTrue(graph.invokeAndGetResponse(Map.of(), config).isError());
		assertEquals(1, calls.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void runsTheWholeBranchWhenItsEntryIsACommandNode(boolean multi) throws Exception {
		var attempts = new CopyOnWriteArrayList<Integer>();
		var siblings = new AtomicInteger();
		var joins = new AtomicInteger();
		var graph = route(multi, run -> {
			attempts.add(run.taskAttempt().orElseThrow());
			return attempts.size() == 1 ? failedFuture(new IllegalStateException("transient")) : completedFuture("ok");
		}, "join").addNode("sibling", (state, run) -> {
			siblings.incrementAndGet();
			return completedFuture(Map.of());
		}).addNode("join", (state, run) -> {
			joins.incrementAndGet();
			return completedFuture(Map.of());
		}).addEdge(START, "sibling").addEdge("sibling", "join").addEdge("join", END)
				.addParallelJoin(START, "join")
				.compile(CompileConfig.builder().nodePolicy("route", RETRY).build());

		var result = graph.stream(Map.of(), config).blockLast(Duration.ofSeconds(5));
		assertEquals(List.of(1, 2), attempts);
		assertEquals(1, workers.get());
		assertEquals(1, siblings.get());
		assertEquals(1, joins.get());
		assertEquals(END, result.node());
	}

	private StateGraph route(boolean multi, Function<RunnableConfig, CompletableFuture<String>> decide) throws Exception {
		return route(multi, decide, END);
	}

	private StateGraph route(boolean multi, Function<RunnableConfig, CompletableFuture<String>> decide,
			String next) throws Exception {
		var graph = new StateGraph(() -> Map.of("log", new AppendStrategy()));
		var mapping = Map.of("ok", "worker");
		Map<String, Object> update = Map.of("log", "chosen");
		if (multi) {
			AsyncMultiCommandAction action = (state, run) -> decide.apply(run)
					.thenApply(key -> new MultiCommand(List.of(key), update));
			graph.addNode("route", action, mapping);
		}
		else {
			AsyncCommandAction action = (state, run) -> decide.apply(run).thenApply(key -> new Command(key, update));
			graph.addNode("route", action, mapping);
		}
		return graph.addNode("worker", (state, run) -> {
			workers.incrementAndGet();
			return completedFuture(Map.of("log", "ran"));
		}).addEdge(START, "route").addEdge("worker", next);
	}

}
