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
package com.alibaba.cloud.ai.graph.agent;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;
import com.alibaba.cloud.ai.graph.agent.node.AgentToolNode;
import com.alibaba.cloud.ai.graph.agent.tool.AsyncToolCallback;
import com.alibaba.cloud.ai.graph.agent.tool.CancellationToken;
import com.alibaba.cloud.ai.graph.agent.tool.DefaultCancellationToken;
import com.alibaba.cloud.ai.graph.agent.tool.StreamingToolCallback;
import com.alibaba.cloud.ai.graph.agent.tool.ToolStreamPart;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.RunEventContext;
import com.alibaba.cloud.ai.graph.streaming.StreamOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.ArrayList;
import java.util.function.Function;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.streaming.RunEvent.Type;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentRunEventTest {

	@Test
	void agentNodeUsesItsOwnScopeAndFinalMessage() throws Exception {
		var agent = ReactAgent.builder().name("researcher").model(model(prompt -> Flux.just(reply("result")))).build();
		var graph = new StateGraph("parent", Map::of).addNode("researcher", agent.asNode(true, false))
				.addEdge(START, "researcher").addEdge("researcher", END).compile();
		var events = graph.streamEvents(Map.of("input", "test"), config(), StreamOptions.all())
				.collectList().block(Duration.ofSeconds(5));
		assertThat(events.stream().filter(event -> event.type() == Type.MODEL_DELTA).findFirst()).hasValueSatisfying(event ->
				assertThat(event.scope().namespace()).extracting(RunEvent.PathSegment::kind)
						.contains(RunEvent.ScopeKind.AGENT));
		assertThat(events.get(events.size() - 1).type()).isEqualTo(Type.RUN_COMPLETED);
	}

	@Test
	void streamsBothToolDeltasAndTheDelegatedModelBeforeCompleting() throws Exception {
		var gate = new CompletableFuture<ToolStreamPart>();
		var received = new CountDownLatch(1);
		var toolCalls = new AtomicInteger();
		var tool = new StreamingToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return ToolDefinition.builder().name("read").description("Read data").inputSchema("{}").build();
			}

			@Override
			public Flux<ToolStreamPart> stream(String arguments, ToolContext context, CancellationToken cancellation) {
				toolCalls.incrementAndGet();
				ToolContextHelper.streamWriter(context).tryEmit("reading", 1);
				return Flux.<ToolStreamPart>just(new ToolStreamPart.Delta("partial")).concatWith(Mono.fromFuture(gate));
			}
		};
		var worker = ReactAgent.builder().name("worker").description("Delegated worker").model(model(prompt -> Flux.just(
				toolResult(prompt) == null ? calls("read", "{}") : reply(toolResult(prompt))))).tools(tool).build();
		var parent = ReactAgent.builder().name("parent").tools(AgentTool.create(worker))
				.model(model(prompt -> Flux.just(toolResult(prompt) == null
						? calls("worker", "{\"input\":\"request\"}") : reply("answer " + toolResult(prompt)))))
				.build();
		var future = parent.streamEvents("request", config(), StreamOptions.all()).doOnNext(event -> {
			if (event.type() == Type.TOOL_DELTA) {
				received.countDown();
			}
		}).collectList().toFuture();
		assertThat(received.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(future).isNotDone();
		gate.complete(new ToolStreamPart.Completed("tool answer"));
		var events = future.get(5, TimeUnit.SECONDS);
		assertThat(toolCalls).hasValue(1);
		assertThat(events).extracting(RunEvent::type).contains(Type.CUSTOM, Type.TOOL_COMPLETED);
		var delta = events.stream().filter(event -> event.type() == Type.TOOL_DELTA).findFirst().orElseThrow();
		assertThat(delta.scope().namespace()).extracting(RunEvent.PathSegment::name).contains("parent", "worker", "read");
		assertThat(delta.data()).isInstanceOfSatisfying(RunEvent.Tool.class, data -> assertThat(data.value()).isEqualTo("partial"));
		assertThat(events.stream().filter(event -> event.type() == Type.MODEL_COMPLETED).map(RunEvent::data))
			.anySatisfy(data -> assertThat(((RunEvent.ModelCompleted) data).message().getText()).isEqualTo("answer tool answer"));
		assertThat(events.get(events.size() - 1).type()).isEqualTo(Type.RUN_COMPLETED);
	}

	@Test
	void rejectsToolDataAfterFinalResultAndPropagatesCancellation() throws Exception {
		var deltas = new ArrayList<>();
		StreamingToolCallback invalid = callback(Flux.just(new ToolStreamPart.Delta("visible"),
				new ToolStreamPart.Completed("final"), new ToolStreamPart.Delta("invalid")));
		var context = new ToolContext(Map.of());
		assertThatThrownBy(() -> invalid.callAsync("{}", context, CancellationToken.NONE,
				value -> Mono.fromRunnable(() -> deltas.add(value))).join())
				.hasRootCauseMessage("Streaming tool emitted data after its final result");
		assertThat(deltas).containsExactly("visible");
		var cancelled = new CountDownLatch(1);
		var activeCall = new DefaultCancellationToken();
		var pending = callback(Flux.<ToolStreamPart>never().doOnCancel(cancelled::countDown))
				.callAsync("{}", context, activeCall);
		activeCall.cancel();
		assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
		assertThat(pending).isCancelled();
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void cancellationDuringToolStartedPreventsCallbackInvocation(boolean sameThread) throws Exception {
		var calls = List.of(new AssistantMessage.ToolCall("one", "function", "sample", "{}"),
				new AssistantMessage.ToolCall("two", "function", "sample", "{}"));
		var message = AssistantMessage.builder().toolCalls(calls).build();
		var state = new OverAllState(Map.of("messages", List.of(message)));
		var invocations = new AtomicInteger();
		var tool = new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return ToolDefinition.builder().name("sample").description("Sample tool").inputSchema("{}").build();
			}

			@Override
			public String call(String arguments) {
				invocations.incrementAndGet();
				return "late";
			}
		};
		var node = AgentToolNode.builder().agentName("parallel").parallelToolExecution(true)
				.toolCallbacks(List.of(tool))
				.toolExecutionExceptionProcessor(DefaultToolExecutionExceptionProcessor.builder().build()).build();
		var tasks = new ArrayBlockingQueue<Runnable>(2);
		var config = RunnableConfig.builder().addParallelNodeExecutor(RunnableConfig.AGENT_TOOL_NAME, tasks::add).build();
		var pending = new CompletableFuture<CompletableFuture<?>>();
		var done = new CompletableFuture<Void>();
		var canceller = Executors.newSingleThreadExecutor();
		try {
			var events = RunEventContext.capture(StreamOptions.all(), context -> {
				pending.complete(node.applyAsync(state, config.withEventContext(context)));
				return Mono.fromFuture(done);
			}).doOnNext(event -> {
				if (event.type() == Type.TOOL_STARTED) {
					// A synchronous subscriber holds the delivery monitor. Cancellation must
					// return without waiting for publication or emitting a terminal event first.
					CompletableFuture.runAsync(() -> pending.join().cancel(true), sameThread ? Runnable::run : canceller)
							.orTimeout(5, TimeUnit.SECONDS).join();
				}
			}).collectList().toFuture();
			var first = tasks.poll(5, TimeUnit.SECONDS);
			assertThat(first).isNotNull();
			// Submission of the second task means the first cancellation handler is installed.
			assertThat(tasks.poll(5, TimeUnit.SECONDS)).isNotNull();
			first.run();
			done.complete(null);
			assertThat(events.get(5, TimeUnit.SECONDS)).extracting(RunEvent::type)
					.containsExactly(Type.TOOL_STARTED, Type.TOOL_CANCELLED);
			assertThat(invocations).hasValue(0);
		}
		finally {
			done.complete(null);
			canceller.shutdownNow();
		}
	}

	@ParameterizedTest
	@ValueSource(strings = { "sync", "async", "interceptor" })
	void parallelTimeoutEndsTheStartedAttemptBeforeTheNextModelTurn(String blockedAt) throws Exception {
		var release = new CompletableFuture<String>();
		var blocked = new CountDownLatch(1);
		var invocations = new AtomicInteger();
		var definition = ToolDefinition.builder().name("slow").description("Slow tool").inputSchema("{}").build();
		var slow = new ToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return definition;
			}

			@Override
			public String call(String arguments) {
				if ("sync".equals(blockedAt)) {
					blocked.countDown();
					return release.join();
				}
				if (invocations.incrementAndGet() == 1) {
					throw new IllegalStateException("retry me");
				}
				return "early-result";
			}
		};
		var async = new AsyncToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return definition;
			}

			@Override
			public String call(String arguments) {
				throw new AssertionError("Expected callAsync");
			}

			@Override
			public CompletableFuture<String> callAsync(String arguments, ToolContext context) {
				blocked.countDown();
				return release;
			}
		};
		var interceptor = new ToolInterceptor() {
			@Override
			public String getName() {
				return "hold-result";
			}

			@Override
			public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
				var response = handler.call(request);
				if ("interceptor".equals(blockedAt) && "slow".equals(request.getToolName())) {
					response = handler.call(request);
					blocked.countDown();
					release.join();
				}
				return response;
			}
		};
		var calls = List.of(new AssistantMessage.ToolCall("slow-id", "function", "slow", "{}"),
				new AssistantMessage.ToolCall("fast-id", "function", "sample", "{}"));
		var nextTurn = new CompletableFuture<String>();
		var answer = new CompletableFuture<ChatResponse>();
		var order = new CopyOnWriteArrayList<String>();
		var timeout = new RunEvent.Tool("slow-id", 0, "slow", "Error: Tool execution timed out");
		var model = model(prompt -> {
			var result = toolResult(prompt);
			if (result == null) {
				var message = AssistantMessage.builder().toolCalls(calls).build();
				return Flux.just(new ChatResponse(List.of(new Generation(message))));
			}
			order.add("model");
			nextTurn.complete(result);
			return Mono.fromFuture(answer).flux();
		});
		var agent = ReactAgent.builder().name("parallel").model(model).interceptors(interceptor)
				.tools("async".equals(blockedAt) ? async : slow, callback(Flux.just(new ToolStreamPart.Completed("ok"))))
				.parallelToolExecution(true).maxParallelTools(2).toolExecutionTimeout(Duration.ofMillis(1200)).build();
		var workers = Executors.newFixedThreadPool(2);
		var config = RunnableConfig.builder().addParallelNodeExecutor(RunnableConfig.AGENT_TOOL_NAME, workers).build();
		try {
			var run = agent.streamEvents("request", config, StreamOptions.all()).doOnNext(event -> {
				if (event.type() == Type.TOOL_FAILED && timeout.equals(event.data())) {
					order.add("timeout");
				}
			}).collectList().toFuture();
			assertThat(blocked.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(nextTurn.get(5, TimeUnit.SECONDS)).isEqualTo("Error: Tool execution timed out");
			release.complete("late-success");
			// Keep the stream open until the losing worker has returned.
			workers.shutdown();
			assertThat(workers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
			answer.complete(reply("done"));
			var events = run.get(5, TimeUnit.SECONDS);
			var attempts = events.stream().filter(event -> event.data() instanceof RunEvent.Tool tool
					&& tool.toolCallId().equals("slow-id")).toList();
			if ("interceptor".equals(blockedAt)) {
				assertThat(attempts).extracting(RunEvent::type)
						.containsExactly(Type.TOOL_STARTED, Type.TOOL_FAILED, Type.TOOL_STARTED, Type.TOOL_FAILED);
				assertThat(attempts.get(1).data()).isEqualTo(new RunEvent.Tool("slow-id", 0, "slow", "Error: retry me"));
				assertThat(attempts.get(2).scope()).isNotEqualTo(attempts.get(0).scope());
				assertThat(attempts.get(3).scope()).isEqualTo(attempts.get(2).scope());
			}
			else {
				assertThat(attempts).extracting(RunEvent::type).containsExactly(Type.TOOL_STARTED, Type.TOOL_FAILED);
			}
			assertThat(attempts.get(1).scope()).isEqualTo(attempts.get(0).scope());
			assertThat(order).containsExactly("timeout", "model");
			assertThat(events).extracting(RunEvent::data).contains(new RunEvent.Tool("fast-id", 1, "sample", "ok"));
		}
		finally {
			release.complete("cleanup");
			answer.complete(reply("cleanup"));
			workers.shutdownNow();
		}
	}

	private static StreamingToolCallback callback(Flux<ToolStreamPart> parts) {
		return new StreamingToolCallback() {
			@Override
			public ToolDefinition getToolDefinition() {
				return ToolDefinition.builder().name("sample").description("Sample tool").inputSchema("{}").build();
			}

			@Override
			public Flux<ToolStreamPart> stream(String arguments, ToolContext context, CancellationToken cancellation) {
				return parts;
			}
		};
	}

	private static String toolResult(Prompt prompt) {
		return prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
				.reduce((left, right) -> right).map(result -> result.getResponses().get(0).responseData()).orElse(null);
	}

	private static ChatModel model(Function<Prompt, Flux<ChatResponse>> response) {
		return new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				return response.apply(prompt).blockLast();
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return response.apply(prompt);
			}
		};
	}

	private static ChatResponse calls(String name, String args) {
		var call = new AssistantMessage.ToolCall(name + "-call", "function", name, args);
		return new ChatResponse(List.of(new Generation(AssistantMessage.builder().toolCalls(List.of(call)).build())));
	}

	private static ChatResponse reply(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}

	private static RunnableConfig config() {
		return RunnableConfig.builder().threadId("agent-events").build();
	}
}
