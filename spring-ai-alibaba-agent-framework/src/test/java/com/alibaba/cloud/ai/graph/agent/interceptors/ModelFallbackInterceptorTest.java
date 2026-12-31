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
package com.alibaba.cloud.ai.graph.agent.interceptors;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.context.ContextWindowExceededException;
import com.alibaba.cloud.ai.graph.agent.context.ContextWindowPolicy;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitExceededException;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitHook;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.modelfallback.ModelFallbackInterceptor;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.utils.FinishReasonMetadata;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class ModelFallbackInterceptorTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void stopsFallbackImmediatelyOnWrappedModelCallLimitExceeded(boolean stream) {
		var fallback1 = mock(ChatModel.class);
		var fallback2 = mock(ChatModel.class);
		var interceptor = ModelFallbackInterceptor.builder()
			.addFallbackModel(fallback1)
			.addFallbackModel(fallback2)
			.build();
		var attempts = new AtomicInteger();
		var budgetError = new ModelCallLimitExceededException(1, 1, 1, 1);

		var thrown = assertThrows(ModelCallLimitExceededException.class, () -> {
			var response = interceptor.interceptModel(ModelRequest.builder().build(), request -> {
				attempts.incrementAndGet();
				if (stream) {
					return ModelResponse.of(Flux.error(new IllegalStateException("wrapped", budgetError)));
				}
				throw new IllegalStateException("wrapped", budgetError);
			});
			if (stream) {
				@SuppressWarnings("unchecked")
				var chunks = (Flux<ChatResponse>) response.getMessage();
				chunks.collectList().block(TIMEOUT);
			}
		});

		assertSame(budgetError, thrown);
		assertEquals(1, attempts.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void exhaustedBudgetStopsDispatchingAdditionalFallbackModels(boolean stream) {
		var primary = failingModel("primary transient error");
		var fallback1 = answeringModel("fallback-1");
		var fallback2 = answeringModel("fallback-2");
		var innerInterceptorCalls = new AtomicInteger();
		var countingInterceptor = new ModelInterceptor() {
			@Override
			public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
				innerInterceptorCalls.incrementAndGet();
				return handler.call(request);
			}

			@Override
			public String getName() {
				return "CountingInterceptor";
			}
		};
		var fallbackInterceptor = ModelFallbackInterceptor.builder()
			.addFallbackModel(fallback1)
			.addFallbackModel(fallback2)
			.build();
		var hook = ModelCallLimitHook.builder()
			.runLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR)
			.build();
		var agent = ReactAgent.builder()
			.name("fallback-budget")
			.model(primary)
			.interceptors(fallbackInterceptor, countingInterceptor)
			.hooks(hook)
			.saver(new MemorySaver())
			.build();

		assertThrows(ModelCallLimitExceededException.class, () -> {
			if (stream) {
				var config = RunnableConfig.builder().threadId("t1").addMetadata("_stream_", true).build();
				agent.stream("hello", config).blockLast(TIMEOUT);
			}
			else {
				agent.call("hello", RunnableConfig.builder().threadId("t1").build());
			}
		});

		// Primary call consumes the single slot and fails; fallback1 triggers the budget check.
		// Fallback2 must never be dispatched after ModelCallLimitExceededException.
		assertEquals(2, innerInterceptorCalls.get());
	}

	@Test
	void preservesRevisedAssistantMessageAndUsageWhenStreamingFallbackReturnsCompletedMessage() {
		var fallbackModel = mock(ChatModel.class);
		var interceptor = ModelFallbackInterceptor.builder().addFallbackModel(fallbackModel).build();
		var attempts = new AtomicInteger();
		var revisedMessage = new AssistantMessage("Redacted fallback response");
		var usage = new DefaultUsage(12, 5, 17);
		var providerResponse = new ChatResponse(
				List.of(new Generation(new AssistantMessage("Raw unredacted provider response"))),
				ChatResponseMetadata.builder()
					.id("fallback-reply-1")
					.model("fallback-model")
					.usage(usage)
					.keyValue("provider-note", "internal raw payload")
					.build());

		var response = interceptor.interceptModel(ModelRequest.builder().build(), request -> {
			if (attempts.incrementAndGet() == 1) {
				return ModelResponse.of(Flux.error(new RuntimeException("primary stream failure")));
			}
			return ModelResponse.of(revisedMessage, providerResponse);
		});
		@SuppressWarnings("unchecked")
		var chunks = (Flux<ChatResponse>) response.getMessage();
		var results = chunks.collectList().block(TIMEOUT);

		assertNotNull(results);
		assertEquals(2, attempts.get());
		assertEquals(1, results.size());
		var completed = results.get(0);
		assertSame(revisedMessage, completed.getResult().getOutput());
		assertEquals("fallback-reply-1", completed.getMetadata().getId());
		assertEquals("fallback-model", completed.getMetadata().getModel());
		assertEquals(12, completed.getMetadata().getUsage().getPromptTokens());
		assertEquals(5, completed.getMetadata().getUsage().getCompletionTokens());
		assertEquals(17, completed.getMetadata().getUsage().getTotalTokens());
		assertFalse(completed.getMetadata().containsKey("provider-note"));
	}

	@Test
	void preservesFinishReasonMetadataWhenStreamingFallbackReturnsCompletedMessage() {
		var fallbackModel = mock(ChatModel.class);
		var interceptor = ModelFallbackInterceptor.builder().addFallbackModel(fallbackModel).build();
		var attempts = new AtomicInteger();
		var toolCall = new AssistantMessage.ToolCall("blocked-1", "function", "lookup", "{}");
		var revisedMessage = AssistantMessage.builder()
			.content("Filtered fallback response")
			.toolCalls(List.of(toolCall))
			.build();
		var generationMetadata = ChatGenerationMetadata.builder()
			.finishReason("provider_guardrail")
			.finishReasonCategory(FinishReasonCategory.FILTERED)
			.contentFilter("safety")
			.metadata("raw-generation-note", "internal raw payload")
			.build();
		var providerResponse = new ChatResponse(
				List.of(new Generation(new AssistantMessage("Raw provider response"), generationMetadata)),
				ChatResponseMetadata.builder().id("fallback-filtered-1").model("fallback-model").build());

		var response = interceptor.interceptModel(ModelRequest.builder().build(), request -> {
			if (attempts.incrementAndGet() == 1) {
				return ModelResponse.of(Flux.error(new RuntimeException("primary stream failure")));
			}
			return ModelResponse.of(revisedMessage, providerResponse);
		});
		@SuppressWarnings("unchecked")
		var chunks = (Flux<ChatResponse>) response.getMessage();
		var results = chunks.collectList().block(TIMEOUT);

		assertNotNull(results);
		assertEquals(2, attempts.get());
		assertEquals(1, results.size());
		var completed = results.get(0);
		assertSame(revisedMessage, completed.getResult().getOutput());
		assertEquals("provider_guardrail", completed.getResult().getMetadata().getFinishReason());
		assertEquals(FinishReasonCategory.FILTERED, completed.getResult().getMetadata().getFinishReasonCategory());
		assertTrue(completed.getResult().getMetadata().getContentFilters().contains("safety"));
		assertFalse(completed.getResult().getMetadata().containsKey("raw-generation-note"));

		var finalized = FinishReasonMetadata.apply(completed.getResult().getOutput(),
				completed.getResult().getMetadata());
		assertFalse(finalized.hasToolCalls());
		assertEquals("provider_guardrail", finalized.getMetadata().get(FinishReasonMetadata.FINISH_REASON));
		assertEquals("FILTERED", finalized.getMetadata().get(FinishReasonMetadata.CATEGORY));
	}

	@Test
	void streamingFallbackAcceptsCompletedMessageWithoutProviderResponse() {
		var fallbackModel = mock(ChatModel.class);
		var interceptor = ModelFallbackInterceptor.builder().addFallbackModel(fallbackModel).build();
		var attempts = new AtomicInteger();
		var revisedMessage = new AssistantMessage("Recovered fallback response");

		var response = interceptor.interceptModel(ModelRequest.builder().build(), request -> {
			if (attempts.incrementAndGet() == 1) {
				return ModelResponse.of(Flux.error(new RuntimeException("primary stream failure")));
			}
			return ModelResponse.of(revisedMessage);
		});
		@SuppressWarnings("unchecked")
		var chunks = (Flux<ChatResponse>) response.getMessage();
		var results = chunks.collectList().block(TIMEOUT);

		assertNotNull(results);
		assertEquals(2, attempts.get());
		assertEquals(1, results.size());
		assertSame(revisedMessage, results.get(0).getResult().getOutput());
	}

	@Test
	void contextWindowExceededStillFallsBackToTargetWithContextWindowPolicy() {
		var unbudgetedFallback = mock(ChatModel.class);
		var budgetedFallback = mock(ChatModel.class);
		var interceptor = ModelFallbackInterceptor.builder()
			.addFallbackModel(unbudgetedFallback)
			.addFallbackModel(budgetedFallback, ContextWindowPolicy.builder(10_000).build())
			.build();
		var attempts = new AtomicInteger();
		var recovered = new AssistantMessage("handled by large-window fallback");

		var response = interceptor.interceptModel(ModelRequest.builder().build(), request -> {
			if (attempts.incrementAndGet() == 1) {
				throw new ContextWindowExceededException(2_000, 1_000, null);
			}
			assertSame(budgetedFallback, request.getModelTarget().model());
			return ModelResponse.of(recovered);
		});

		assertEquals(2, attempts.get());
		assertSame(recovered, response.getMessage());
	}

	private static ChatModel failingModel(String message) {
		return new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				throw new IllegalStateException(message);
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.error(new IllegalStateException(message));
			}
		};
	}

	private static ChatModel answeringModel(String text) {
		return new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.just(call(prompt));
			}
		};
	}

}
