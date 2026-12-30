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
package com.alibaba.cloud.ai.graph.agent.hooks.modelcalllimit;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.context.ContextWindowPolicy;
import com.alibaba.cloud.ai.graph.agent.flow.agent.LoopAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.SequentialAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.loop.LoopMode;
import com.alibaba.cloud.ai.graph.agent.hook.AgentHook;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import com.alibaba.cloud.ai.graph.agent.hook.ModelHook;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitExceededException;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitHook;
import com.alibaba.cloud.ai.graph.agent.interceptor.modelfallback.ModelFallbackInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.modelretry.ModelRetryInterceptor;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelCallBudgetTest {

	private final AtomicInteger calls = new AtomicInteger();

	private final ChatModel model = failFirst(0);

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void runLimitStopsRetriesAndResetsOnTheNextInvocation(boolean stream) throws Exception {
		var hook = ModelCallLimitHook.builder().runLimit(1).exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR).build();
		var agent = retryingAgent(hook, 1);

		var failure = assertThrows(ModelCallLimitExceededException.class, () -> invoke(agent, stream, "a"));
		assertEquals(1, failure.getRunCount());
		assertEquals(1, calls.get());
		assertEquals("ok", invoke(agent, stream, "a"));
		assertEquals(2, calls.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void exhaustedBudgetBypassesEvenAnUnconditionalRetryPolicy(boolean stream) {
		var decisions = new AtomicInteger();
		var retry = ModelRetryInterceptor.builder().initialDelay(0).retryableExceptionPredicate(error -> {
			if (error instanceof ModelCallLimitExceededException) {
				decisions.incrementAndGet();
			}
			return true;
		}).build();
		var hook = ModelCallLimitHook.builder().runLimit(1).threadLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR).build();
		var agent = ReactAgent.builder().name("retry").model(failFirst(1)).interceptors(retry)
			.hooks(hook).saver(new MemorySaver()).build();

		var error = assertThrows(ModelCallLimitExceededException.class, () -> invoke(agent, stream, "a"));
		assertEquals(1, error.getRunCount());
		assertEquals(1, error.getThreadCount());
		assertEquals(0, decisions.get());
		var next = assertThrows(ModelCallLimitExceededException.class, () -> invoke(agent, stream, "a"));
		assertEquals(0, next.getRunCount());
		assertEquals(1, calls.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void localWindowRejectionLeavesTheSlotForTheFallback(boolean stream) throws Exception {
		var fallback = ModelFallbackInterceptor.builder()
			.addFallbackModel(model, ContextWindowPolicy.builder(10_000).build()).build();
		var agent = ReactAgent.builder().name("window").model(failFirst(1)).interceptors(fallback)
			.contextWindowPolicy(ContextWindowPolicy.builder(1).build())
			.hooks(ModelCallLimitHook.builder().runLimit(1).build()).build();

		assertEquals("ok", invoke(agent, stream, "a"));
		assertEquals(1, calls.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void endReturnsTheLimitMessageInsteadOfRetrying(boolean stream) throws Exception {
		var agent = retryingAgent(ModelCallLimitHook.builder().threadLimit(1).build(), 1);

		assertEquals("Model call limits exceeded: thread limit (1/1)", invoke(agent, stream, "a"));
		assertEquals("Model call limits exceeded: thread limit (1/1)", invoke(agent, stream, "a"));
		assertEquals(1, calls.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void successfulRetryConsumesExactlyTwoThreadSlots(boolean stream) throws Exception {
		var hook = ModelCallLimitHook.builder().runLimit(2).threadLimit(3)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR).build();
		var agent = retryingAgent(hook, 1);

		assertEquals("ok", invoke(agent, stream, "a"));
		assertEquals(2, calls.get());
		assertEquals("ok", invoke(agent, stream, "a"));
		var failure = assertThrows(ModelCallLimitExceededException.class, () -> invoke(agent, stream, "a"));
		assertEquals(3, failure.getThreadCount());
		assertEquals(0, failure.getRunCount());
		assertEquals(3, calls.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void exhaustedRetriesRemainChargedOnlyToTheFailingThread(boolean stream) throws Exception {
		var hook = ModelCallLimitHook.builder().threadLimit(3)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR).build();
		var agent = retryingAgent(hook, 3);

		var error = assertThrows(RuntimeException.class, () -> invoke(agent, stream, "a"));
		assertTrue(error.getMessage().contains("maximum number of retries reached"));
		assertEquals(3, calls.get());
		var failure = assertThrows(ModelCallLimitExceededException.class, () -> invoke(agent, stream, "a"));
		assertEquals(3, failure.getThreadCount());
		assertEquals("ok", invoke(agent, stream, "b"));
		assertEquals(4, calls.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void failedRequestWithoutRetryKeepsItsErrorBehaviorAndConsumesOneSlot(boolean stream) throws Exception {
		var hook = ModelCallLimitHook.builder().threadLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR).build();
		var agent = ReactAgent.builder().name("plain").model(failFirst(1)).hooks(hook).saver(new MemorySaver()).build();

		if (stream) {
			var error = assertThrows(IllegalStateException.class, () -> invoke(agent, true, "a"));
			assertEquals("network timeout", error.getMessage());
		}
		else {
			assertEquals("Exception: network timeout", invoke(agent, false, "a"));
		}
		assertThrows(ModelCallLimitExceededException.class, () -> invoke(agent, stream, "a"));
		assertEquals(1, calls.get());
	}

	@Test
	void checkedStreamFailureConsumesTheThreadSlotAndPreservesTheError() throws Exception {
		var failure = new IOException("connection reset");
		var streamingModel = new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				throw new AssertionError("Expected a streaming request");
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				var chunk = new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
				return Flux.defer(() -> calls.incrementAndGet() == 1
						? Flux.just(chunk).concatWith(Flux.error(failure)) : Flux.just(chunk));
			}
		};
		var hook = ModelCallLimitHook.builder().threadLimit(1).runLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR).build();
		var agent = ReactAgent.builder().name("stream").model(streamingModel).hooks(hook).saver(new MemorySaver()).build();
		var config = RunnableConfig.builder().threadId("a").addMetadata("_stream_", true).build();

		var terminal = agent.stream("hello", config).materialize().blockLast(Duration.ofSeconds(10));
		assertSame(failure, terminal.getThrowable());
		var limit = assertThrows(ModelCallLimitExceededException.class, () -> invoke(agent, true, "a"));
		assertEquals(1, limit.getThreadCount());
		assertEquals(0, limit.getRunCount());
		assertEquals(1, calls.get());
		assertEquals("ok", invoke(agent, true, "b"));
		assertEquals(2, calls.get());
	}

	@Test
	void onlyThreadBudgetSurvivesANewInvocation() throws Exception {
		var hook = ModelCallLimitHook.builder().threadLimit(2).runLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR).build();
		var agent = ReactAgent.builder().name("budget").model(model).hooks(List.of(hook))
			.saver(new MemorySaver()).build();

		assertEquals("ok", agent.call("one", config("a")).getText());
		assertEquals("ok", agent.call("two", config("a")).getText());
		var failure = assertThrows(ModelCallLimitExceededException.class, () -> agent.call("three", config("a")));
		assertEquals(2, failure.getThreadCount());
		assertEquals(0, failure.getRunCount());
		assertEquals("ok", agent.call("one", config("b")).getText());
		assertEquals(3, calls.get());
	}

	@Test
	void endReplacesThePreviousOutputWithoutCallingTheModel() throws Exception {
		var hook = ModelCallLimitHook.builder().threadLimit(1).build();
		var agent = ReactAgent.builder().name("answerer").model(model).outputKey("answer")
			.hooks(List.of(hook)).saver(new MemorySaver()).build();
		var run = config("a");

		assertEquals("ok", agent.call("one", run).getText());
		assertEquals("Model call limits exceeded: thread limit (1/1)", agent.call("two", run).getText());
		assertEquals(1, calls.get());
	}

	@Test
	void aMissingOrReusedExecutionIdCannotCarryTheRunBudgetIntoAnotherRun() {
		var hook = ModelCallLimitHook.builder().threadLimit(3).runLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR).build();
		for (boolean hasId : List.of(false, true)) {
			var data = new HashMap<String, Object>();
			if (hasId) {
				data.put(GraphLifecycleListener.EXECUTION_ID_KEY, "old");
			}
			var run = config("a");
			data.putAll(hook.afterModel(new OverAllState(data), run).join());
			var restored = new OverAllState(data);
			var failure = assertThrows(ModelCallLimitExceededException.class, () -> hook.beforeModel(restored, run));
			assertEquals(1, failure.getRunCount());
			assertEquals(1, failure.getThreadCount());
			assertEquals(0, hook.beforeModel(restored, config("a")).join().size());
		}
	}

	@Test
	void independentCallsWithoutASaverDoNotShareCounts() throws Exception {
		var hook = ModelCallLimitHook.builder().threadLimit(1).runLimit(1).build();
		var agent = ReactAgent.builder().name("stateless").model(model).hooks(List.of(hook)).build();
		var run = config("a");
		assertEquals("ok", agent.call("one", run).getText());
		assertEquals("ok", agent.call("two", run).getText());
		assertEquals(2, calls.get());
	}

	@Test
	void flowHooksUseTheirOwningAgentName() throws Exception {
		var hook = ModelCallLimitHook.builder().threadLimit(1).build();
		var child = ReactAgent.builder().name("child").model(model).build();
		var flow = SequentialAgent.builder().name("flow").subAgents(List.of(child)).hooks(List.of(hook)).build();
		flow.getGraph();
		assertEquals("flow", hook.getAgentName());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void loopEndsBeforeTheNextChildCallAndRunsCleanup(boolean stream) throws Exception {
		var limit = ModelCallLimitHook.builder().runLimit(1).build();
		var cleanup = new AtomicInteger();
		var dispatched = new AtomicInteger();
		var observer = new ModelHook() {
			@Override
			public String getName() {
				return "observer";
			}

			@Override
			public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
				dispatched.incrementAndGet();
				return CompletableFuture.completedFuture(Map.of());
			}
		};
		var lifecycle = new AgentHook() {
			@Override
			public String getName() {
				return "lifecycle";
			}

			@Override
			public CompletableFuture<Map<String, Object>> afterAgent(OverAllState state, RunnableConfig config) {
				cleanup.incrementAndGet();
				return CompletableFuture.completedFuture(Map.of());
			}
		};
		var child = ReactAgent.builder().name("worker").model(model).build();
		var loop = LoopAgent.builder().name("loop").subAgent(child).loopStrategy(LoopMode.count(3))
			.hooks(List.of(lifecycle, limit, observer)).build();

		var state = stream ? loop.stream("work").blockLast(Duration.ofSeconds(10)).state()
				: loop.invoke("work").orElseThrow();

		assertEquals(1, calls.get());
		assertEquals(1, dispatched.get());
		assertEquals(1, cleanup.get());
		assertTrue(state.value("jump_to").isEmpty());
		var messages = state.<List<Message>>value("messages").orElseThrow();
		assertEquals("Model call limits exceeded: run limit (1/1)", messages.get(messages.size() - 1).getText());
	}

	@Test
	void arrayLoopOnlyHonorsAnEndRequestedByTheCurrentHook() throws Exception {
		var lifecycle = new AgentHook() {
			@Override
			public String getName() {
				return "lifecycle";
			}
		};
		var previous = new ModelHook() {
			@Override
			public String getName() {
				return "previous";
			}

			@Override
			public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
				return CompletableFuture.completedFuture(Map.of("jump_to", JumpTo.end));
			}
		};
		var limit = ModelCallLimitHook.builder().runLimit(1).build();
		var child = ReactAgent.builder().name("worker").model(model).build();
		var loop = LoopAgent.builder().name("items").subAgent(child).loopStrategy(LoopMode.array())
			.hooks(List.of(lifecycle, previous, limit)).build();

		loop.invoke("[\"first\",\"second\",\"third\"]").orElseThrow();

		assertEquals(1, calls.get());
	}

	private ReactAgent retryingAgent(ModelCallLimitHook hook, int failures) {
		return ReactAgent.builder().name("retry").model(failFirst(failures)).hooks(hook).saver(new MemorySaver())
			.interceptors(ModelRetryInterceptor.builder().maxAttempts(3).initialDelay(0).build()).build();
	}

	private ChatModel failFirst(int failures) {
		return new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				if (calls.incrementAndGet() <= failures) {
					throw new IllegalStateException("network timeout");
				}
				return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.defer(() -> Flux.just(call(prompt)));
			}
		};
	}

	private static String invoke(ReactAgent agent, boolean stream, String thread) throws Exception {
		if (!stream) {
			return agent.call("hello", config(thread)).getText();
		}
		var config = RunnableConfig.builder().threadId(thread).addMetadata("_stream_", true).build();
		var output = agent.stream("hello", config).blockLast(Duration.ofSeconds(10));
		var messages = output.state().<List<Message>>value("messages").orElseThrow();
		return messages.get(messages.size() - 1).getText();
	}

	private static RunnableConfig config(String thread) {
		return RunnableConfig.builder().threadId(thread).addMetadata("_stream_", false).build();
	}

}
