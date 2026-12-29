/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.agent.durable;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.file.FileSystemSaver;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableProtocol;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.DurableTypes.Commit;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.Signal;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.DurableTypes.TurnStatus;
import io.agentscope.durable.DurableTypes.WaitCondition;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.HarnessContext;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.durable.http.DurableHttpApi;
import io.agentscope.durable.http.DurableHttpResponse;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DurableAgentTest {

	@TempDir
	Path directory;

	final RunnableConfig parent = RunnableConfig.builder().threadId("order-42").build();

	final AtomicInteger effects = new AtomicInteger();

	final AtomicInteger notifications = new AtomicInteger();

	DurableRuntime host(boolean bank) {
		return DurableRuntime.builder().backend(new TransactionalSessionBackend(JdbcRecordStore.sqlite(directory.resolve("refund.db"))))
				.harness("refund", "v1", new HarnessAdapter() {
					public Capabilities capabilities() {
						return new Capabilities("1", RecoveryBoundary.CHECKPOINT, EventDelivery.COMPLETED, false, List.of("text"));
					}

					public void execute(HarnessContext context) {
						var frame = context.initialFrame();
						boolean waiting = bank && frame.signals().isEmpty();
						if (!waiting) {
							effects.incrementAndGet();
						}
						context.commit(new Commit("commit-" + frame.turn().revision(), frame.turn().revision(),
								DurableJson.value(Map.of("x.bank", bank)), List.of(), List.of(),
								frame.signals().stream().map(Signal::id).toList(), List.of(),
								waiting ? TurnStatus.WAITING : TurnStatus.SUCCEEDED,
								waiting ? new WaitCondition("x.bank", 0) : null,
								waiting ? null : DurableJson.value("paid " + frame.input().at("/content/0/text").asText()), null));
					}
				}).build();
	}

	CompiledGraph graph(DurableAgent node) throws Exception {
		var saver = FileSystemSaver.builder().targetFolder(directory.resolve("parent")).build();
		return new StateGraph().addNode("refund", node.asNode())
				.addNode("notify", state -> CompletableFuture.completedFuture(Map.of("count", notifications.incrementAndGet())))
				.addEdge(StateGraph.START, "refund").addEdge("refund", "notify").addEdge("notify", StateGraph.END)
				.compile(CompileConfig.builder().taskCheckpoints(true)
						.saverConfig(SaverConfig.builder().register(saver).build()).build());
	}

	DurableAgent node(DurableGateway gateway) {
		return DurableAgent.builder().gateway(gateway).definition("refund").outputKey("result")
				.cancelWithParent(true).observeFor(Duration.ofMillis(2)).build();
	}

	ThreadKey key(DurableTask task) {
		return new ThreadKey(new SessionKey(task.namespace(), task.sessionId()), task.threadId());
	}

	@Test
	void lostReceiptResumeAcrossHostsAndRejectLateNotifications() throws Exception {
		var admitted = new AtomicReference<String>();
		try (var runtime = host(false)) {
			var local = new EmbeddedDurable(runtime);
			var graph = graph(node((op, payload) -> {
				var reply = local.invoke(op, payload);
				if (op.equals("submit")) {
					admitted.set(reply.get("turnId").asString());
					throw new IllegalStateException("lost ack");
				}
				return reply;
			}));
			assertThatThrownBy(() -> graph.invoke(Map.of("input", "order-42"), parent)).hasStackTraceContaining("lost ack");
		}
		DurableTask task;
		String interruption;
		try (var runtime = host(false)) {
			var node = node(new EmbeddedDurable(runtime));
			var graph = graph(node);
			graph.invokeAndGetOutput(Map.of(), parent.withResume());
			var pause = graph.getPendingInterruption(parent).orElseThrow();
			task = node.pending(pause).orElseThrow();
			interruption = pause.interruptionId().orElseThrow();
			assertThat(task.turnId()).isEqualTo(admitted.get());
			assertThat(task.applied()).isFalse();
			assertThat(new DurableWakeup(graph, node).check(parent)).isEmpty();
			runtime.tick(key(task));
		}
		try (var runtime = host(false)) {
			var node = node(new EmbeddedDurable(runtime));
			var graph = graph(node);
			var wakeup = new DurableWakeup(graph, node);
			var finalState = wakeup.check(parent).orElseThrow().state();
			assertThat(finalState.data()).containsEntry("result", "paid order-42");
			assertThat(node.task(finalState).orElseThrow().applied()).isTrue();
			assertThat(wakeup.check(parent)).isEmpty();
			assertThatThrownBy(() -> graph.invoke(Map.of(), parent.withResumeIfPending(interruption)))
					.hasStackTraceContaining("No pending interruption");
			assertThat(notifications).hasValue(1);
			assertThat(effects).hasValue(1);
			graph.invokeAndGetOutput(Map.of("input", "order-43"), parent);
			assertThat(node.pending(graph.getPendingInterruption(parent).orElseThrow()).orElseThrow().requestId())
					.isNotEqualTo(task.requestId());
		}
	}

	private CompiledGraph parallel(DurableAgent left, DurableAgent right) throws Exception {
		var saver = FileSystemSaver.builder().targetFolder(directory.resolve("parallel")).build();
		return new StateGraph().addNode("left", left.asNode()).addNode("right", right.asNode())
				.addNode("done", state -> CompletableFuture.completedFuture(Map.of("count", notifications.incrementAndGet())))
				.addEdge(StateGraph.START, "left").addEdge(StateGraph.START, "right").addEdge(StateGraph.START, "done")
				.addEdge("left", StateGraph.END).addEdge("right", StateGraph.END).addEdge("done", StateGraph.END)
				.compile(CompileConfig.builder().taskCheckpoints(true)
						.saverConfig(SaverConfig.builder().register(saver).build()).build());
	}

	@Test
	void cancelsOnlyTheOptedInSecondBranchFromTheParentInterruption() throws Exception {
		try (var runtime = host(false)) {
			var gateway = new EmbeddedDurable(runtime);
			var left = DurableAgent.builder().name("left").gateway(gateway).definition("refund").outputKey("a").build();
			var right = DurableAgent.builder().name("right").gateway(gateway).definition("refund").outputKey("b")
					.cancelWithParent(true).build();
			var graph = parallel(left, right);
			graph.invokeAndGetOutput(Map.of("input", "order-42"), parent);
			var pause = graph.getPendingInterruption(parent).orElseThrow();
			assertThat(pause.pendingInterruptions()).hasSize(2);
			var first = left.pending(pause.pendingInterruptions().get(0)).orElseThrow();
			var second = right.pending(pause.pendingInterruptions().get(1)).orElseThrow();
			assertThat(left.cancelChild(pause, "cancel-left")).isEmpty();
			assertThat(right.cancelChild(pause, "cancel-right")).isPresent();
			runtime.tick(key(second));
			runtime.tick(key(first));
			assertThat(right.refresh(second).status()).isEqualTo(DurableTask.Status.CANCELLED);
			assertThat(left.refresh(first).status()).isEqualTo(DurableTask.Status.SUCCEEDED);
			assertThat(effects).hasValue(1);
		}
	}

	@Test
	void wakesOnlyTheReadyParallelBranchAndJoinsWithoutReplayingItsSibling() throws Exception {
		try (var runtime = host(false)) {
			var gateway = new EmbeddedDurable(runtime);
			var left = DurableAgent.builder().name("left").gateway(gateway).definition("refund").outputKey("a").build();
			var right = DurableAgent.builder().name("right").gateway(gateway).definition("refund").outputKey("b").build();
			var graph = parallel(left, right);
			graph.invokeAndGetOutput(Map.of("input", "order-42"), parent);
			var pauses = graph.getPendingInterruption(parent).orElseThrow().pendingInterruptions();
			assertThat(pauses).hasSize(2);
			var first = pauses.stream().flatMap(pause -> left.pending(pause).stream()).findFirst().orElseThrow();
			var second = pauses.stream().flatMap(pause -> right.pending(pause).stream()).findFirst().orElseThrow();
			runtime.tick(key(second));
			var wakeup = new DurableWakeup(graph, right);
			assertThat(wakeup.check(parent)).isPresent();
			var remaining = graph.getPendingInterruption(parent).orElseThrow();
			assertThat(left.pending(remaining)).contains(first);
			assertThat(wakeup.check(parent)).isEmpty();
			assertThatThrownBy(() -> graph.invoke(Map.of(), parent.withResumeIfPending(right.interruptionId(second))))
					.hasStackTraceContaining("No pending interruption");
			runtime.tick(key(first));
			var result = new DurableWakeup(graph, left).check(parent).orElseThrow().state();
			assertThat(result.data()).containsEntry("a", "paid order-42").containsEntry("b", "paid order-42");
			assertThat(graph.getPendingInterruption(parent)).isEmpty();
			assertThat(notifications).hasValue(1);
			assertThat(effects).hasValue(2);
		}
	}

	@Test
	void pauseResumeSignalAndCancellationAreExplicit() throws Exception {
		try (var runtime = host(true)) {
			var local = new EmbeddedDurable(runtime);
			var node = node(local);
			var graph = graph(node);
			graph.invokeAndGetOutput(Map.of("input", "order-42"), parent);
			var pause = graph.getPendingInterruption(parent).orElseThrow();
			var task = node.pending(pause).orElseThrow();
			task.pause(local, "pause");
			runtime.tick(key(task));
			var paused = node.refresh(task);
			assertThat(paused.status()).isEqualTo(DurableTask.Status.PAUSED);
			paused.resume(local, "resume");
			runtime.tick(key(task));
			assertThat(node.refresh(task).status()).isEqualTo(DurableTask.Status.WAITING);
			assertThat(task.interactions(local).size()).isZero();
			task.signal(local, "bank-42", "x.bank", DurableTask.JSON.valueToTree("accepted"));
			runtime.tick(key(task));
			assertThat(new DurableWakeup(graph, node).check(parent)).isPresent();
			graph.invokeAndGetOutput(Map.of("input", "order-43"), parent);
			var next = graph.getPendingInterruption(parent).orElseThrow();
			var child = node.pending(next).orElseThrow();
			assertThat(node.cancelChild(next, "cancel")).isPresent();
			runtime.tick(key(child));
			assertThat(node.refresh(child).status()).isEqualTo(DurableTask.Status.CANCELLED);
			assertThatThrownBy(() -> new DurableWakeup(graph, node).check(parent)).hasStackTraceContaining("CANCELLED");
			assertThat(effects).hasValue(1);
		}
	}

	@Test
	void retryWithChangedInputConflictsEvenWhenNoParentReceiptWasSaved() throws Exception {
		try (var runtime = host(false)) {
			var local = new EmbeddedDurable(runtime);
			var lost = node((op, payload) -> {
				var result = local.invoke(op, payload);
				if (op.equals("submit")) {
					throw new IllegalStateException("lost");
				}
				return result;
			});
			var graph = graph(lost);
			assertThatThrownBy(() -> graph.invoke(Map.of("input", "original"), parent)).hasStackTraceContaining("lost");
			var changed = node(local);
			var restored = graph(changed);
			assertThatThrownBy(() -> restored.invoke(Map.of("input", "changed"), parent.withResume()))
					.isInstanceOfSatisfying(DurableGateway.Failure.class, ex -> assertThat(ex.code()).isEqualTo("CONFLICT"));
			assertThat(notifications).hasValue(0);
		}
	}

	@Test
	void mappingFailureReusesTheCommittedChildResult() throws Exception {
		try (var runtime = host(false)) {
			var local = new EmbeddedDurable(runtime);
			var attempts = new AtomicInteger();
			var node = DurableAgent.builder().runtime(runtime).definition("refund").output(result -> {
				if (attempts.incrementAndGet() == 1) {
					throw new IllegalStateException("mapping failed");
				}
				return result.asString();
			}).build();
			var graph = graph(node);
			graph.invokeAndGetOutput(Map.of("input", "order-42"), parent);
			var task = node.pending(graph.getPendingInterruption(parent).orElseThrow()).orElseThrow();
			runtime.tick(key(task));
			var wakeup = new DurableWakeup(graph, node);
			assertThatThrownBy(() -> wakeup.check(parent)).hasStackTraceContaining("mapping failed");
			assertThat(task.progress(local).path("turn").path("status").asString()).isEqualTo("SUCCEEDED");
			assertThat(wakeup.check(parent).orElseThrow().state().data()).containsEntry("output", "paid order-42");
			assertThat(effects).hasValue(1);
			assertThat(notifications).hasValue(1);
		}
	}

	@Test
	void taskChannelRulesAreValidatedBeforeAdmission() throws Exception {
		var agent = node((op, data) -> { throw new AssertionError("unexpected admission"); });
		var saver = FileSystemSaver.builder().targetFolder(directory.resolve("rules")).build();
		var config = CompileConfig.builder().taskCheckpoints(true)
			.saverConfig(SaverConfig.builder().register(saver).build()).build();
		var strategies = KeyStrategy.builder().addSuffixStrategy("Task", KeyStrategy.APPEND);
		var graph = new StateGraph(strategies.build()).addNode("refund", agent.asNode())
			.addEdge(StateGraph.START, "refund").addEdge("refund", StateGraph.END);
		assertThatThrownBy(() -> graph.compile(config)).hasMessageContaining("replace-only");

		var action = agent.asNode().actionFactory().apply(config);
		var initial = new OverAllState(Map.of("input", "order-42")).registerKeyStrategyRules(strategies.build().rules());
		var run = RunnableConfig.builder(parent).addMetadata(RunnableConfig.TASK_ID_METADATA_KEY, "task-42").build();
		assertThatThrownBy(() -> action.apply(initial, run).get(5, TimeUnit.SECONDS))
			.hasRootCauseMessage("Use a replace-only Durable task channel");

		var exact = strategies.addStrategy("refundTask", KeyStrategy.REPLACE).build();
		new StateGraph(exact).addNode("refund", agent.asNode())
			.addEdge(StateGraph.START, "refund").addEdge("refund", StateGraph.END).compile(config);
	}

	@Test
	void configurationIsCheckedAtCompileTime() throws Exception {
		var node = node((op, data) -> { throw new AssertionError("unexpected admission"); });
		var graph = new StateGraph().addNode("refund", node.asNode())
				.addEdge(StateGraph.START, "refund").addEdge("refund", StateGraph.END);
		assertThatThrownBy(graph::compile).hasMessageContaining("checkpoint saver");
	}

	@Test
	void linkageErrorCompletesTheNodeFutureExceptionally() throws Exception {
		var runtime = mock(DurableRuntime.class);
		var linkageError = new NoSuchMethodError("some.other.Library#method");
		when(runtime.invoke(any(DurableProtocol.Request.class))).thenThrow(linkageError);
		var node = DurableAgent.builder().runtime(runtime).definition("refund").outputKey("result").build();
		var action = node.asNode().actionFactory().apply(CompileConfig.builder().build());
		var config = RunnableConfig.builder().threadId("order-42")
				.addMetadata(RunnableConfig.TASK_ID_METADATA_KEY, "task-42").build();
		var future = action.apply(new OverAllState(Map.of("input", "order-42")), config);

		var execution = assertThrows(ExecutionException.class, () -> future.get(5, TimeUnit.SECONDS));
		assertThat(execution.getCause()).isInstanceOfSatisfying(IllegalStateException.class, ex -> {
			assertThat(ex).hasMessage("Failed to invoke Durable operation createSession");
			assertThat(ex.getCause()).isSameAs(linkageError);
		});
	}

	@Test
	void earlyCompletionIsRediscoveredByTheBootScan() throws Exception {
		try (var runtime = host(false)) {
			var local = new EmbeddedDurable(runtime);
			var node = node(local);
			var graph = graph(node);
			graph.invokeAndGetOutput(Map.of("input", "order-42"), parent);
			var task = node.pending(graph.getPendingInterruption(parent).orElseThrow()).orElseThrow();
			runtime.tick(key(task));
			var restored = graph(node);
			var scheduler = Executors.newSingleThreadScheduledExecutor();
			var error = new AtomicReference<Exception>();
			try {
				var scan = new DurableWakeup(restored, node).watch(scheduler, () -> List.of(parent),
						Duration.ofHours(1), error::set);
				scheduler.submit(() -> {}).get(5, TimeUnit.SECONDS);
				scan.cancel(false);
				assertThat(error.get()).isNull();
				assertThat(restored.getState(parent).state().data()).containsEntry("result", "paid order-42");
				assertThat(notifications).hasValue(1);
			}
			finally {
				scheduler.shutdownNow();
			}
		}
	}

	@Test
	void competingHostsReadTheSamePauseButOnlyOneAdvances() throws Exception {
		try (var runtime = host(false)) {
			var local = new EmbeddedDurable(runtime);
			var node = node(local);
			var graph = graph(node);
			graph.invokeAndGetOutput(Map.of("input", "order-42"), parent);
			var task = node.pending(graph.getPendingInterruption(parent).orElseThrow()).orElseThrow();
			runtime.tick(key(task));
			var readers = new CountDownLatch(2);
			DurableGateway barrier = (op, payload) -> {
				var result = local.invoke(op, payload);
				if (op.equals("getTurnProgress")) {
					readers.countDown();
					try {
						assertThat(readers.await(5, TimeUnit.SECONDS)).isTrue();
					}
					catch (InterruptedException ex) {
						Thread.currentThread().interrupt();
						throw new AssertionError(ex);
					}
				}
				return result;
			};
			var first = new DurableWakeup(graph(node(barrier)), node(barrier));
			var second = new DurableWakeup(graph(node(barrier)), node(barrier));
			var pool = Executors.newFixedThreadPool(2);
			try {
				var results = pool.invokeAll(List.of(() -> compete(first), () -> compete(second)));
				assertThat(List.of(results.get(0).get(), results.get(1).get())).containsExactlyInAnyOrder(true, false);
				assertThat(notifications).hasValue(1);
				assertThat(effects).hasValue(1);
			}
			finally {
				pool.shutdownNow();
			}
		}
	}

	private boolean compete(DurableWakeup wakeup) {
		try {
			return wakeup.check(parent).isPresent();
		}
		catch (IllegalStateException | IllegalArgumentException ex) {
			assertThat(ex.getMessage()).containsAnyOf("already active", "No pending interruption", "lease");
			return false;
		}
	}

	@Test
	void malformedReplyUnknownVersionAndPortableNumbersFailClosed() throws Exception {
		var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		var response = new AtomicReference<>("{\"version\":\"durable.v1\",\"result\":{}}");
		var requests = new AtomicInteger();
		server.createContext("/", exchange -> {
			try (exchange) {
				requests.incrementAndGet();
				var bytes = response.get().getBytes(StandardCharsets.UTF_8);
				exchange.sendResponseHeaders(200, bytes.length);
				exchange.getResponseBody().write(bytes);
			}
		});
		server.start();
		try {
			var http = new DurableHttpGateway(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));
			var query = DurableTask.JSON.createObjectNode();
			assertThatThrownBy(() -> http.invoke("capabilities", query)).isInstanceOfSatisfying(
					DurableGateway.Failure.class, ex -> assertThat(ex.code()).isEqualTo("UNAVAILABLE"));
			response.set("{\"version\":\"unknown\"}");
			assertThatThrownBy(() -> http.invoke("capabilities", query)).isInstanceOfSatisfying(
					DurableGateway.Failure.class, ex -> assertThat(ex.code()).isEqualTo("INCOMPATIBLE"));
			query.put("amount", 9007199254740993L);
			assertThatThrownBy(() -> http.invoke("submit", query)).hasMessageContaining("exact values");
			assertThat(requests).hasValue(2);
		}
		finally {
			server.stop(0);
		}
	}

	@Test
	void remoteRoundTripAndChangedInputConflict() throws Exception {
		try (var runtime = host(false)) {
			var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/user", exchange -> {
				try (exchange) {
					DurableHttpResponse response;
					try {
						var request = DurableJson.parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
						response = DurableHttpResponse.result(DurableHttpApi.invoke(runtime, exchange, (req, op, ns, session) -> {}, request));
					}
					catch (Exception error) {
						response = DurableHttpResponse.error(error);
					}
					exchange.sendResponseHeaders(response.status(), response.body().length);
					exchange.getResponseBody().write(response.body());
				}
			});
			server.start();
			try {
				var http = new DurableHttpGateway(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/user"));
				var node = DurableAgent.builder().definition("refund").gateway(http).invocationKey("operation").build();
				var graph = graph(node);
				graph.invokeAndGetOutput(Map.of("input", "order-42", "operation", "refund-1"), parent);
				var task = node.pending(graph.getPendingInterruption(parent).orElseThrow()).orElseThrow();
				runtime.tick(key(task));
				assertThat(new DurableWakeup(graph, node).check(parent).orElseThrow().state().data())
						.containsEntry("output", "paid order-42");
				assertThatThrownBy(() -> graph.invoke(Map.of("input", "changed", "operation", "refund-1"), parent))
						.hasStackTraceContaining("Input or definition changed");
				assertThatThrownBy(() -> http.invoke("submit", DurableTask.JSON.createObjectNode()))
						.isInstanceOf(DurableGateway.Failure.class);
			}
			finally {
				server.stop(0);
			}
		}
	}
}
