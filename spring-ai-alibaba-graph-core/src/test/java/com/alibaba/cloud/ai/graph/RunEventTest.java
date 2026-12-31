/*
 * Copyright 2026 the original author or authors.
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

import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.MultiCommand;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.action.Send;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.streaming.ModelEvents;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.RunEventContext;
import com.alibaba.cloud.ai.graph.streaming.StreamOptions;
import com.alibaba.cloud.ai.graph.streaming.StreamWriter;
import com.alibaba.cloud.ai.graph.utils.ChatResponseStreamAggregator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncMultiCommandAction.node_async;
import static com.alibaba.cloud.ai.graph.streaming.RunEvent.Type;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunEventTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(5);

	@Test
	void unindexedToolCallsInSeparateChunksHaveIndependentArgumentDeltas() {
		var events = RunEventContext.capture(StreamOptions.all(), context -> {
			var model = new ModelEvents(context);
			return Flux.just(toolChunk("a", "{"), toolChunk("b", "{"), toolChunk("b", "{}"),
					toolChunk("a", "{\"x\":1}")).concatMap(model::chunk);
		}).map(event -> ((RunEvent.ModelDelta) event.data()).toolArgument()).collectList().block(TIMEOUT);

		assertThat(events).extracting(RunEvent.ToolArgument::id).containsExactly("a", "b", "b", "a");
		assertThat(events).extracting(RunEvent.ToolArgument::index).containsExactly(0, 1, 1, 0);
		assertThat(events).extracting(RunEvent.ToolArgument::arguments).containsExactly("{", "{", "}", "\"x\":1}");
	}

	@Test
	void unindexedToolCallsPreservePrefixRepeatedAndWhitespaceFragments() throws Exception {
		var nested = RunEventContext.capture(StreamOptions.all(), context -> {
			var model = new ModelEvents(context);
			return Flux.just(toolChunk("n", "{\"filter\":"), toolChunk("n", "{"), toolChunk("n", "\"x\":1}}"))
					.concatMap(model::chunk);
		}).map(event -> ((RunEvent.ModelDelta) event.data()).toolArgument().arguments()).collectList().block(TIMEOUT);
		assertThat(nested).containsExactly("{\"filter\":", "{", "\"x\":1}}");

		var repeatedAndSpace = RunEventContext.capture(StreamOptions.all(), context -> {
			var model = new ModelEvents(context);
			return Flux.just(toolChunk("r", "{\"n\":1"), toolChunk("r", "0"), toolChunk("r", "0"),
					toolChunk("r", ",\"s\":\"a"), toolChunk("r", " "), toolChunk("r", "b\"}"))
					.concatMap(model::chunk);
		}).map(event -> ((RunEvent.ModelDelta) event.data()).toolArgument().arguments()).collectList().block(TIMEOUT);
		assertThat(repeatedAndSpace).containsExactly("{\"n\":1", "0", "0", ",\"s\":\"a", " ", "b\"}");

		// Shared-stream consistency between ModelEvents deltas and ChatResponseStreamAggregator
		ObjectMapper mapper = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
		List<Map.Entry<List<String>, String>> sharedCases = List.of(
				Map.entry(List.of(" ", "{\"x\":", "{\"x\":1}"), " {\"x\":1}"),
				Map.entry(List.of(" {\"x\":", "{\"x\":1}}"), " {\"x\":{\"x\":1}}"),
				Map.entry(List.of("{\"x\":", "{\"x\":", "{\"x\":1}"), "{\"x\":1}"),
				Map.entry(List.of("{", "{", "{\"x\":1}"), "{\"x\":1}"),
				Map.entry(List.of("{\"ok\":", "{\"ok\":tru", "{\"ok\":true}"), "{\"ok\":true}"),
				Map.entry(List.of("{\"x\":1", "{\"x\":1.", "{\"x\":1.2}"), "{\"x\":1.2}"),
				Map.entry(List.of("{\"s\":\"a", "{\"s\":\"a ", "b\"}"), "{\"s\":\"a b\"}"),
				Map.entry(List.of(" [\"", "[\",\"t", "rue\"]"), " [\"[\",\"true\"]"),
				Map.entry(List.of("[\"", "[\",\"]t", "\"]"), "[\"[\",\"]t\"]"),
				Map.entry(List.of("[\"", "[\",\",tx", "\"]"), "[\"[\",\",tx\"]"),
				Map.entry(List.of("[\"", "\u3000[\"]"), "[\"\u3000[\"]"),
				Map.entry(List.of(" [\"", "[\",\"ok\"]"), " [\"[\",\"ok\"]"),
				Map.entry(List.of("{\"x\":1} ", "{\"x\":1}"), "{\"x\":1} "),
				Map.entry(List.of("{\"filter\":", "{", "\"x\":1}}"), "{\"filter\":{\"x\":1}}"),
				Map.entry(List.of("[", "[1]]"), "[[1]]"),
				Map.entry(java.util.Arrays.asList("{\"x\":", null, "1}"), "{\"x\":1}"));
		for (var testCase : sharedCases) {
			List<ChatResponse> responses = testCase.getKey().stream()
					.map(arg -> new ChatResponse(List.of(new Generation(toolChunk("shared", arg)))))
					.toList();
			Flux<ChatResponse> stream = Flux.fromIterable(responses);
			var aggregated = ChatResponseStreamAggregator.aggregate(stream, false).block(TIMEOUT);
			var deltas = RunEventContext.capture(StreamOptions.all(), context -> {
				var model = new ModelEvents(context);
				return stream.map(r -> r.getResult().getOutput()).concatMap(model::chunk);
			}).map(event -> {
				String args = ((RunEvent.ModelDelta) event.data()).toolArgument().arguments();
				return args == null ? "" : args;
			}).collectList().block(TIMEOUT);
			String reconstructed = String.join("", deltas);
			String finalArgs = aggregated.getResult().getOutput().getToolCalls().get(0).arguments();
			assertThat(reconstructed).isEqualTo(testCase.getValue());
			assertThat(finalArgs).isEqualTo(testCase.getValue());
			assertThat(mapper.readTree(finalArgs)).isNotNull();
		}
	}

	@Test
	void explicitPartIndexDoesNotDisplaceAFreePositionalIndex() {
		var call = new AssistantMessage.ToolCall("indexed", "function", "lookup", "{}");
		var part = new ToolCallPart(call, null, Map.of());
		var indexed = AssistantMessage.builder().parts(List.of(StreamingParts.complete(part, 4))).build();
		var deltas = RunEventContext.capture(StreamOptions.all(), context -> {
			var model = new ModelEvents(context);
			return Flux.just(indexed, toolChunk("first", "{}"), toolChunk("second", "{}")).concatMap(model::chunk);
		}).map(event -> ((RunEvent.ModelDelta) event.data()).toolArgument()).collectList().block(TIMEOUT);

		assertThat(deltas).extracting(RunEvent.ToolArgument::index).containsExactly(4, 0, 1);
		assertThat(deltas).extracting(RunEvent.ToolArgument::arguments).containsExactly("{}", "{}", "{}");
	}

	private static AssistantMessage toolChunk(String id, String arguments) {
		var call = new AssistantMessage.ToolCall(id, "function", "lookup", arguments);
		return AssistantMessage.builder().toolCalls(List.of(call)).build();
	}

	@Test
	void rootEventStreamKeepsCheckpointsAndRequestedStateSnapshots() throws Exception {
		var graph = new StateGraph(() -> Map.of("log", new AppendStrategy()))
				.addNode("first", (state, run) -> completedFuture(Map.of("log", "first")))
				.addNode("second", (state, run) -> completedFuture(Map.of("log", "second")))
				.addEdge(START, "first").addEdge("first", "second").addEdge("second", END)
				.compile(checkpoint(false));
		var run = runConfig();
		var outcome = graph.streamEvents(Map.of(), run).blockLast(TIMEOUT);
		assertThat(outcome.type()).isEqualTo(Type.RUN_COMPLETED);
		assertThat(((RunEvent.State) outcome.data()).values()).containsEntry("log", List.of("first", "second"));
		assertThat(graph.getState(run).state().<List<String>>value("log")).contains(List.of("first", "second"));

		var snapshots = graph.streamEvents(Map.of(), RunnableConfig.builder().threadId("snapshots").build(),
						StreamOptions.all())
				.filter(event -> event.type() == Type.STATE_VALUE && event.scope().nodeId() != null)
				.map(event -> ((RunEvent.State) event.data()).values().get("log"))
				.collectList().block(TIMEOUT);
		assertThat(snapshots).containsExactly(List.of("first"), List.of("first", "second"));
	}

	@Test
	void liveChildEventsArriveBeforeParentCommitsItsMappedResult() throws Exception {
		var done = new CompletableFuture<ChatResponse>();
		var firstChunk = new CountDownLatch(1);
		var calls = new AtomicInteger();
		var child = graph("child", "model", (state, run) -> {
			calls.incrementAndGet();
			return completedFuture(Map.of("messages", Flux.just(reply("first")).concatWith(Mono.fromFuture(done))));
		});
		var parent = graph("parent", "wrapper", (state, run) -> {
			assertThat(run.streamWriter().tryEmit("progress", 1)).isEqualTo(StreamWriter.Result.ACCEPTED);
			return run.runChild(child, Map.of()).map(output -> {
				var message = output.state().<AssistantMessage>value("messages").orElseThrow();
				return Map.<String, Object>of("answer", message.getText());
			}).toFuture();
		});
		var result = parent.streamEvents(Map.of(), runConfig(), StreamOptions.all()).doOnNext(event -> {
			if (event.type() == Type.MODEL_DELTA) {
				firstChunk.countDown();
			}
		}).collectList().toFuture();
		assertThat(firstChunk.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(result).isNotDone();
		done.complete(reply(" last"));
		var events = result.get(5, TimeUnit.SECONDS);
		assertThat(calls).hasValue(1);
		assertThat(events).extracting(RunEvent::runId).containsOnly(events.get(0).runId());
		assertThat(events).extracting(RunEvent::sequence).isSorted().doesNotHaveDuplicates();
		var delta = events.stream().filter(event -> event.type() == Type.MODEL_DELTA).findFirst().orElseThrow();
		assertThat(delta.scope().namespace()).extracting(RunEvent.PathSegment::name)
				.containsExactly("parent", "wrapper", "child", "model");
		var outcome = events.get(events.size() - 1);
		assertThat(outcome.type()).isEqualTo(Type.RUN_COMPLETED);
		assertThat(((RunEvent.State) outcome.data()).values()).containsEntry("answer", "first last");
	}

	@Test
	void twoInvocationsOfSameChildGetDistinctScopesAndSharedRunProjections() throws Exception {
		var calls = new AtomicInteger();
		var child = graph("worker", "model", (state, run) -> {
			calls.incrementAndGet();
			return completedFuture(Map.of("messages", Flux.just(reply("answer"))));
		});
		var parent = graph("parent", "delegate", (state, run) -> run.runChild(child, Map.of())
			.then(run.runChild(child, Map.of())).thenReturn(Map.<String, Object>of("done", true)).toFuture());
		try (var handle = parent.eventRun(Map.of(), runConfig(), StreamOptions.all())) {
			var starts = handle.subgraphs().collectList().toFuture();
			var messages = handle.messages().collectList().toFuture();
			handle.start();
			handle.start();
			var outcome = handle.output().block(TIMEOUT);
			assertThat(handle.output().block(TIMEOUT)).isSameAs(outcome);
			var children = starts.get(5, TimeUnit.SECONDS);
			assertThat(children).extracting(childRun -> childRun.scope().scopeId())
					.hasSize(2).doesNotHaveDuplicates();
			assertThat(children.get(0).output().block(TIMEOUT).type()).isEqualTo(Type.RUN_COMPLETED);
			assertThat(messages.get(5, TimeUnit.SECONDS)).extracting(RunEvent::runId).containsOnly(outcome.runId());
			assertThat(calls).hasValue(2);
		}
	}

	@Test
	void mappedSubgraphResumesAndOnlyWritesSelectedData() throws Exception {
		var compile = checkpoint(false);
		var child = new StateGraph("child", Map::of).addNode("before", (state, run) ->
				completedFuture(Map.of("internal", "secret")))
			.addNode("after", (state, run) -> completedFuture(Map.of("output", state.value("value").orElseThrow())))
			.addEdge(START, "before").addEdge("before", "after").addEdge("after", END)
			.compile(CompileConfig.builder(compile).interruptBefore("after").build());
		var parent = new StateGraph("parent", Map::of)
			.addNode("nested", child, state -> Map.of("value", state.value("input").orElseThrow()),
					write -> write.containsKey("output") ? Map.of("result", write.get("output")) : Map.of())
			.addEdge(START, "nested").addEdge("nested", END).compile(compile);
		var initial = parent.streamEvents(Map.of("input", "hello"), runConfig(), StreamOptions.all()).blockLast(TIMEOUT);
		assertThat(initial.type()).isEqualTo(Type.RUN_PAUSED);
		var events = parent.streamEvents(Map.of(), runConfig().withResume(), StreamOptions.all()).collectList().block(TIMEOUT);
		var result = events.get(events.size() - 1);
		assertThat(result.type()).isEqualTo(Type.RUN_COMPLETED);
		assertThat(((RunEvent.State) result.data()).values()).containsEntry("result", "hello").doesNotContainKey("internal");
		assertThat(result.runId()).isNotEqualTo(initial.runId());
	}

	@Test
	void resolvesPausedParallelBranchesWithoutTaskCheckpoints() throws Exception {
		var siblings = new AtomicInteger();
		var graph = new StateGraph(() -> Map.of("log", new AppendStrategy()))
			.addNode("worker", (state, run) -> {
				if (state.value("log").isEmpty()) {
					var pause = InterruptionMetadata.builder("worker", state).build();
					return completedFuture(new NodePause(pause).withUpdates(Map.of("log", "paused")));
				}
				return completedFuture(Map.of("log", "finished"));
			}).addNode("sibling", (state, run) -> {
				siblings.incrementAndGet();
				return completedFuture(Map.of("log", "sibling"));
			}).addEdge(START, "worker").addEdge(START, "sibling").addEdge("worker", END).addEdge("sibling", END)
			.compile(checkpoint(false));
		var config = runConfig();
		var paused = (InterruptionMetadata) graph.stream(Map.of(), config).blockLast(TIMEOUT);
		var resumed = graph.stream(Map.of(), RunnableConfig.builder(config).addHumanFeedback(paused).build())
				.blockLast(TIMEOUT);
		assertThat(resumed.state().<List<String>>value("log")).contains(List.of("paused", "finished", "sibling"));
		assertThat(siblings).hasValue(1);
	}

	@Test
	void durableDispatchKeepsTheOriginalResolvedTarget() throws Exception {
		var calls = new AtomicInteger();
		var graph = new StateGraph()
			.addNode("route", node_async((state, run) -> MultiCommand.dispatch(List.of(new Send("left", Map.of())), Map.of())),
					Map.of("left", "worker", "worker", "other"))
			.addNode("worker", (state, run) -> {
				if (calls.getAndIncrement() == 0) {
					return CompletableFuture.failedFuture(new IllegalStateException("temporary"));
				}
				return completedFuture(Map.of("result", "worker"));
			}).addNode("other", (state, run) -> completedFuture(Map.of("result", "other")))
			.addEdge(START, "route").addEdge("worker", END).addEdge("other", END).compile(checkpoint(true));
		var run = runConfig();
		assertThatThrownBy(() -> graph.stream(Map.of(), run).blockLast(TIMEOUT)).hasMessageContaining("temporary");
		assertThat(graph.stream(Map.of(), run.withResume()).blockLast(TIMEOUT).state().<String>value("result"))
				.contains("worker");
		assertThat(calls).hasValue(2);
	}

	private static CompileConfig checkpoint(boolean tasks) {
		return CompileConfig.builder().saverConfig(SaverConfig.builder().register(new MemorySaver()).build())
				.taskCheckpoints(tasks).build();
	}

	@Test
	void slowConsumerBackpressuresChunksAndKeepsTheRootOutcome() throws Exception {
		int total = 2048;
		var produced = new AtomicInteger();
		var graph = graph("root", "model", (state, run) -> completedFuture(Map.of("messages",
				Flux.range(1, total).map(index -> {
					produced.incrementAndGet();
					return reply("x");
				}))));
		var options = new StreamOptions(Set.of(RunEvent.Channel.MESSAGES), false, false, false, 2, 4096);
		var received = new AtomicInteger();
		var terminal = new CompletableFuture<RunEvent>();
		var subscriber = new BaseSubscriber<RunEvent>() {
			@Override
			protected void hookOnSubscribe(Subscription subscription) {
			}

			@Override
			protected void hookOnNext(RunEvent event) {
				if (event.type() == Type.MODEL_DELTA) {
					received.incrementAndGet();
				}
				if (event.type() == Type.RUN_COMPLETED) {
					terminal.complete(event);
				}
			}

			@Override
			protected void hookOnError(Throwable error) {
				terminal.completeExceptionally(error);
			}
		};
		graph.streamEvents(Map.of(), runConfig(), options).subscribe(subscriber);
		try {
			assertThat(produced.get()).isBetween(1, total - 1);
			subscriber.requestUnbounded();
			assertThat(terminal.get(5, TimeUnit.SECONDS).type()).isEqualTo(Type.RUN_COMPLETED);
			assertThat(received).hasValue(total);
		}
		finally {
			subscriber.dispose();
		}
	}

	@Test
	void cancellingAnEventsSubscriberCancelsTheModelAndClosesItsWriter() throws Exception {
		var writer = new AtomicReference<StreamWriter>();
		var cancelled = new CountDownLatch(1);
		var first = new CountDownLatch(1);
		var graph = graph("root", "model", (state, run) -> {
			writer.set(run.streamWriter());
			return completedFuture(Map.of("messages", Flux.just(reply("first"))
					.concatWith(Flux.<ChatResponse>never().doOnCancel(cancelled::countDown))));
		});
		var subscription = graph.streamEvents(Map.of(), runConfig(), StreamOptions.all()).subscribe(event -> {
			if (event.type() == Type.MODEL_DELTA) {
				first.countDown();
			}
		});
		try {
			assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
		}
		finally {
			subscription.dispose();
		}
		assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(writer.get().tryEmit("late", 1)).isEqualTo(StreamWriter.Result.CLOSED);
	}

	@Test
	void anyOfPublishesOnlyTheWinnerAndSignalsTruncatedCandidateData() throws Exception {
		var readyToWin = new CompletableFuture<ChatResponse>();
		var loserStarted = new CountDownLatch(1);
		var loserCancelled = new CountDownLatch(1);
		var graph = new StateGraph()
			.addNode("winner", (state, run) -> completedFuture(Map.of("answer",
					Flux.range(0, 20).map(index -> reply("win")).concatWith(Mono.fromFuture(readyToWin)))))
			.addNode("loser", (state, run) -> completedFuture(Map.of("answer",
					Flux.just(reply("lose")).concatWith(Flux.<ChatResponse>never()
						.doOnCancel(loserCancelled::countDown)
						.doOnRequest(demand -> loserStarted.countDown())))))
			.addEdge(START, "winner").addEdge(START, "loser")
			.addEdge("winner", END).addEdge("loser", END).compile();
		var config = RunnableConfig.builder(runConfig()).defaultParallelAggregationStrategy(NodeAggregationStrategy.ANY_OF).build();
		var options = new StreamOptions(Set.of(RunEvent.Channel.MESSAGES, RunEvent.Channel.LIFECYCLE),
				true, false, false, 8, 8192);
		var seen = new AtomicInteger();
		var future = graph.streamEvents(Map.of(), config, options).doOnNext(event -> {
			if (event.type() == Type.MODEL_DELTA) {
				seen.incrementAndGet();
			}
		}).collectList().toFuture();
		assertThat(loserStarted.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(seen).hasValue(0);
		readyToWin.complete(reply("done"));
		var events = future.get(5, TimeUnit.SECONDS);
		assertThat(loserCancelled.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(events).extracting(RunEvent::type).contains(Type.TRUNCATED, Type.MODEL_COMPLETED);
		assertThat(events.stream().filter(event -> event.type() == Type.MODEL_DELTA || event.type() == Type.MODEL_COMPLETED))
				.allSatisfy(event -> assertThat(event.scope().nodeId()).isEqualTo("winner"));
		assertThat(events.get(events.size() - 1).type()).isEqualTo(Type.RUN_COMPLETED);
	}

	@Test
	void anyOfCancelsLosingBranchesWhenTheWinnerIsSelected() throws Exception {
		var readyToWin = new CompletableFuture<ChatResponse>();
		var loserReady = new CompletableFuture<Void>();
		var loserCancelledAt = new AtomicLong();
		var afterCompletedAt = new AtomicLong();
		var graph = new StateGraph()
			.addNode("winner", (state, run) -> completedFuture(Map.of("answer",
					Flux.just(reply("win")).concatWith(Mono.fromFuture(readyToWin)))))
			.addNode("loser", (state, run) -> completedFuture(Map.of("answer",
					Flux.just(reply("lose"))
						.concatWith(Flux.<ChatResponse>never()
							.doOnSubscribe(subscription -> loserReady.complete(null))
							.doOnCancel(() -> loserCancelledAt.compareAndSet(0, System.nanoTime()))))))
			.addNode("after", (state, run) -> {
				try {
					Thread.sleep(300);
				}
				catch (InterruptedException interruption) {
					Thread.currentThread().interrupt();
				}
				afterCompletedAt.set(System.nanoTime());
				return completedFuture(Map.of("after", "done"));
			})
			.addEdge(START, "winner").addEdge(START, "loser")
			.addEdge("winner", "after").addEdge("loser", "after")
			.addEdge("after", END).compile();
		var config = RunnableConfig.builder(runConfig())
			.defaultParallelAggregationStrategy(NodeAggregationStrategy.ANY_OF).build();
		var options = new StreamOptions(Set.of(RunEvent.Channel.MESSAGES, RunEvent.Channel.LIFECYCLE),
				true, false, false, 8, 8192).withCandidateLifecycle(true);
		var future = graph.streamEvents(Map.of(), config, options).collectList().toFuture();
		loserReady.get(5, TimeUnit.SECONDS);
		readyToWin.complete(reply("done"));
		var events = future.get(5, TimeUnit.SECONDS);
		assertThat(loserCancelledAt.get()).isPositive().isLessThan(afterCompletedAt.get());
		assertThat(events).filteredOn(event -> event.type() == Type.CANDIDATE)
				.extracting(event -> ((RunEvent.CandidateStatus) event.data()).phase())
				.containsExactly(RunEvent.CandidateStatus.Phase.STARTED, RunEvent.CandidateStatus.Phase.STARTED,
						RunEvent.CandidateStatus.Phase.SELECTED, RunEvent.CandidateStatus.Phase.CANCELLED);
		assertThat(events.get(events.size() - 1).type()).isEqualTo(Type.RUN_COMPLETED);
	}

	@Test
	void cancellingLosingBranchesDoesNotNotifyAFinishedPauseBranchAgain() throws Exception {
		var afterCounts = new ConcurrentHashMap<String, AtomicInteger>();
		var pauseFinished = new CountDownLatch(1);
		var graph = new StateGraph(() -> Map.of())
			.addNode("pause", (state, run) -> completedFuture(new NodePause(
					InterruptionMetadata.builder("pause", state).build()).withUpdates(Map.of())))
			.addNode("winner", (state, run) -> {
				try {
					if (!pauseFinished.await(5, TimeUnit.SECONDS)) {
						throw new IllegalStateException("pause branch did not finish");
					}
				}
				catch (InterruptedException interruption) {
					Thread.currentThread().interrupt();
				}
				return completedFuture(Map.of("result", "winner"));
			})
			.addEdge(START, "pause").addEdge(START, "winner")
			.addEdge("pause", END).addEdge("winner", END)
			.compile(CompileConfig.builder()
				.saverConfig(SaverConfig.builder().register(new MemorySaver()).build())
				.withLifecycleListener(new GraphLifecycleListener() {
					@Override
					public void after(String nodeId, Map<String, Object> state, RunnableConfig config, Long curTime) {
						afterCounts.computeIfAbsent(nodeId, key -> new AtomicInteger()).incrementAndGet();
						if ("pause".equals(nodeId)) {
							pauseFinished.countDown();
						}
					}
				})
				.build());
		var config = RunnableConfig.builder(runConfig())
			.defaultParallelAggregationStrategy(NodeAggregationStrategy.ANY_OF).build();
		graph.stream(Map.of(), config).blockLast(TIMEOUT);
		assertThat(afterCounts.get("pause")).hasValue(1);
	}

	private static RunnableConfig runConfig() {
		return RunnableConfig.builder().threadId("events").build();
	}

	private static CompiledGraph graph(String name, String node,
			AsyncNodeActionWithConfig action) throws Exception {
		return new StateGraph(name, Map::of).addNode(node, action).addEdge(START, node).addEdge(node, END).compile();
	}

	private static ChatResponse reply(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}
}
