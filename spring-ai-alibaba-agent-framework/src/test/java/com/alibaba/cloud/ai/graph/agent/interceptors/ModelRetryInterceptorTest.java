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

import com.alibaba.cloud.ai.graph.agent.context.ContextWindowExceededException;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitExceededException;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;

import com.alibaba.cloud.ai.graph.agent.interceptor.modelretry.ModelRetryInterceptor;
import com.alibaba.cloud.ai.graph.utils.FinishReasonMetadata;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelRetryInterceptorTest {

	@Test
	void testSuccessOnFirstAttempt() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(100)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			attemptCount.incrementAndGet();
			return ModelResponse.of(new AssistantMessage("Success"));
		};

		ModelRequest request = ModelRequest.builder().build();
		ModelResponse response = interceptor.interceptModel(request, handler);

		assertEquals(1, attemptCount.get(), "应该只调用一次");
		assertEquals("Success", ((AssistantMessage) response.getMessage()).getText());
	}

	@Test
	void testSuccessOnSecondAttempt() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(100)
				.backoffMultiplier(1.5)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			int count = attemptCount.incrementAndGet();
			if (count == 1) {
				throw new RuntimeException("I/O error on POST request");
			}
			return ModelResponse.of(new AssistantMessage("Success on retry"));
		};

		ModelRequest request = ModelRequest.builder().build();
		ModelResponse response = interceptor.interceptModel(request, handler);

		assertEquals(2, attemptCount.get(), "应该调用两次（首次失败，第二次成功）");
		assertEquals("Success on retry", ((AssistantMessage) response.getMessage()).getText());
	}

	@Test
	void testMaxAttemptsReached() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(50)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			attemptCount.incrementAndGet();
			throw new RuntimeException("I/O error: connection timeout");
		};

		ModelRequest request = ModelRequest.builder().build();

		RuntimeException exception = assertThrows(RuntimeException.class, () -> {
			interceptor.interceptModel(request, handler);
		});

		assertEquals(3, attemptCount.get(), "应该尝试3次");
		assertTrue(exception.getMessage().contains("maximum number of retries reached"));
	}

	@Test
	void testNonRetryableException() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(50)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			attemptCount.incrementAndGet();
			throw new RuntimeException("Authentication failed");
		};

		ModelRequest request = ModelRequest.builder().build();

		RuntimeException exception = assertThrows(RuntimeException.class, () -> {
			interceptor.interceptModel(request, handler);
		});

		assertEquals(1, attemptCount.get(), "不可重试的异常应该只尝试一次");
		assertTrue(exception.getMessage().contains("non-retryable exception"));
	}

	@Test
	void testNonRetryableExceptionMessageWithMaxAttemptsOne() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(1)
				.initialDelay(0)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);
		ModelCallHandler handler = request -> {
			attemptCount.incrementAndGet();
			return ModelResponse.of(new AssistantMessage("Exception: Invalid API key"));
		};

		ModelResponse response = interceptor.interceptModel(ModelRequest.builder().build(), handler);

		assertEquals(1, attemptCount.get());
		assertEquals("Exception: Invalid API key", ((AssistantMessage) response.getMessage()).getText());
	}

	@Test
	void testExceptionMessageRetry() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(50)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			int count = attemptCount.incrementAndGet();
			if (count < 3) {
				// Simulate the message returned by AgentLlmNode after capturing an exception.
				return ModelResponse.of(new AssistantMessage("Exception: I/O error on POST request for \"https://api.deepseek.com/chat/completions\": Remote host terminated the handshake"));
			}
			return ModelResponse.of(new AssistantMessage("Success after retry"));
		};

		ModelRequest request = ModelRequest.builder().build();
		ModelResponse response = interceptor.interceptModel(request, handler);

		assertEquals(3, attemptCount.get(), "应该重试直到成功");
		assertEquals("Success after retry", ((AssistantMessage) response.getMessage()).getText());
	}

	@Test
	void testStreamingSuccessOnSecondAttempt() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(0)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			int count = attemptCount.incrementAndGet();
			if (count == 1) {
				return ModelResponse.of(Flux.error(new RuntimeException("I/O error on streaming response")));
			}
			return ModelResponse.of(Flux.just(chatResponse("Success after streaming retry")));
		};

		ModelResponse response = interceptor.interceptModel(ModelRequest.builder().build(), handler);

		assertInstanceOf(Flux.class, response.getMessage());
		@SuppressWarnings("unchecked")
		Flux<ChatResponse> responseFlux = (Flux<ChatResponse>) response.getMessage();
		List<ChatResponse> responses = responseFlux.collectList().block(Duration.ofSeconds(2));

		assertEquals(2, attemptCount.get(), "应该重试流式模型调用");
		assertNotNull(responses);
		assertEquals("Success after streaming retry", responses.get(0).getResult().getOutput().getText());
	}

	@Test
	void preservesResponseUsageWhenStreamingRetryReturnsCompletedMessage() {
		var retry = ModelRetryInterceptor.builder().maxAttempts(2).initialDelay(0).build();
		var attempts = new AtomicInteger();
		var finalMessage = new AssistantMessage("Revised response");
		var usage = new DefaultUsage(9, 4, 13);
		var providerResponse = new ChatResponse(List.of(new Generation(new AssistantMessage("Original response"))),
				ChatResponseMetadata.builder().id("reply-1").model("test-model").usage(usage)
					.keyValue("provider-note", "original response details").build());

		var response = retry.interceptModel(ModelRequest.builder().build(), request -> {
			if (attempts.incrementAndGet() == 1) {
				return ModelResponse.of(Flux.error(new RuntimeException("I/O error on streaming response")));
			}
			return ModelResponse.of(finalMessage, providerResponse);
		});
		@SuppressWarnings("unchecked")
		var chunks = (Flux<ChatResponse>) response.getMessage();
		var results = chunks.collectList().block(Duration.ofSeconds(2));

		assertNotNull(results);
		assertEquals(2, attempts.get());
		assertEquals(1, results.size());
		var completed = results.get(0);
		assertSame(finalMessage, completed.getResult().getOutput());
		assertEquals(9, completed.getMetadata().getUsage().getPromptTokens());
		assertEquals(4, completed.getMetadata().getUsage().getCompletionTokens());
		assertEquals(13, completed.getMetadata().getUsage().getTotalTokens());
		assertEquals("reply-1", completed.getMetadata().getId());
		assertEquals("test-model", completed.getMetadata().getModel());
		assertFalse(completed.getMetadata().containsKey("provider-note"));
	}

	@Test
	void streamingRetryStillAcceptsCompletedMessageWithoutProviderResponse() {
		var retry = ModelRetryInterceptor.builder().maxAttempts(2).initialDelay(0).build();
		var attempts = new AtomicInteger();
		var finalMessage = new AssistantMessage("Recovered response");
		var response = retry.interceptModel(ModelRequest.builder().build(), request -> {
			if (attempts.incrementAndGet() == 1) {
				return ModelResponse.of(Flux.error(new RuntimeException("I/O error on streaming response")));
			}
			return ModelResponse.of(finalMessage);
		});
		@SuppressWarnings("unchecked")
		var chunks = (Flux<ChatResponse>) response.getMessage();
		var results = chunks.collectList().block(Duration.ofSeconds(2));

		assertNotNull(results);
		assertEquals(2, attempts.get());
		assertEquals(1, results.size());
		assertSame(finalMessage, results.get(0).getResult().getOutput());
	}

	@Test
	void testStreamingExceptionMessageRetry() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(0)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			int count = attemptCount.incrementAndGet();
			if (count == 1) {
				return ModelResponse.of(new AssistantMessage("Exception: I/O error before streaming starts"));
			}
			return ModelResponse.of(Flux.just(chatResponse("Streaming recovered")));
		};

		ModelResponse response = interceptor.interceptModel(ModelRequest.builder().build(), handler);

		assertInstanceOf(Flux.class, response.getMessage());
		@SuppressWarnings("unchecked")
		Flux<ChatResponse> responseFlux = (Flux<ChatResponse>) response.getMessage();
		List<ChatResponse> responses = responseFlux.collectList().block(Duration.ofSeconds(2));

		assertEquals(2, attemptCount.get(), "应该重试流式启动阶段异常");
		assertNotNull(responses);
		assertEquals("Streaming recovered", responses.get(0).getResult().getOutput().getText());
	}

	@Test
	void testStreamingRetryUsesCapturedExceptionMessageClassifier() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(0)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			int count = attemptCount.incrementAndGet();
			if (count == 1) {
				return ModelResponse.of(Flux.error(new RuntimeException("I/O error on streaming response")));
			}
			if (count == 2) {
				return ModelResponse.of(new AssistantMessage("Exception: network reset before streaming starts"));
			}
			return ModelResponse.of(Flux.just(chatResponse("Recovered after captured network exception")));
		};

		ModelResponse response = interceptor.interceptModel(ModelRequest.builder().build(), handler);

		assertInstanceOf(Flux.class, response.getMessage());
		@SuppressWarnings("unchecked")
		Flux<ChatResponse> responseFlux = (Flux<ChatResponse>) response.getMessage();
		List<ChatResponse> responses = responseFlux.collectList().block(Duration.ofSeconds(2));

		assertEquals(3, attemptCount.get(), "流式重试中的 Exception: network 消息应该继续按可重试异常处理");
		assertNotNull(responses);
		assertEquals("Recovered after captured network exception", responses.get(0).getResult().getOutput().getText());
	}

	@Test
	void testStreamingNonRetryableException() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(0)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			attemptCount.incrementAndGet();
			return ModelResponse.of(Flux.error(new RuntimeException("Authentication failed")));
		};

		ModelResponse response = interceptor.interceptModel(ModelRequest.builder().build(), handler);

		assertInstanceOf(Flux.class, response.getMessage());
		@SuppressWarnings("unchecked")
		Flux<ChatResponse> responseFlux = (Flux<ChatResponse>) response.getMessage();

		RuntimeException exception = assertThrows(RuntimeException.class,
				() -> responseFlux.collectList().block(Duration.ofSeconds(2)));
		assertEquals(1, attemptCount.get(), "不可重试的流式异常应该只尝试一次");
		assertTrue(exception.getMessage().contains("non-retryable exception"));
	}

	@Test
	void testStreamingRetryPreservesContextWindowFailureFromRetryDispatch() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(0)
				.retryableExceptionPredicate(error -> true)
				.build();
		ContextWindowExceededException overflow = new ContextWindowExceededException(1200, 1000, null);
		AtomicInteger attempts = new AtomicInteger();
		ModelCallHandler handler = request -> {
			if (attempts.incrementAndGet() == 1) {
				return ModelResponse.of(Flux.error(new RuntimeException("I/O error before the first chunk")));
			}
			throw overflow;
		};

		ModelResponse response = interceptor.interceptModel(ModelRequest.builder().build(), handler);
		@SuppressWarnings("unchecked")
		Flux<ChatResponse> responseFlux = (Flux<ChatResponse>) response.getMessage();

		ContextWindowExceededException actual = assertThrows(ContextWindowExceededException.class,
				() -> responseFlux.collectList().block(Duration.ofSeconds(2)));
		assertSame(overflow, actual);
		assertEquals(2, attempts.get());
	}

	@Test
	void cancelledModelCallIsNotRetried() {
		var cancelled = new CancellationException("connection closed by caller");
		var retry = ModelRetryInterceptor.builder().maxAttempts(3).initialDelay(0).build();
		var attempts = new AtomicInteger();

		assertSame(cancelled, assertThrows(CancellationException.class,
				() -> retry.interceptModel(ModelRequest.builder().build(), request -> {
					attempts.incrementAndGet();
					throw cancelled;
				})));
		assertEquals(1, attempts.get());
	}

	@Test
	void wrappedStreamCancellationBeforeFirstChunkIsNotRetried() {
		var cancelled = new CancellationException("subscriber cancelled");
		var failure = new IllegalStateException("I/O error while reading the response", cancelled);
		var retry = ModelRetryInterceptor.builder().maxAttempts(3).initialDelay(0).build();
		var attempts = new AtomicInteger();

		var response = retry.interceptModel(ModelRequest.builder().build(), request -> {
			attempts.incrementAndGet();
			return ModelResponse.of(Flux.error(failure));
		});
		var chunks = assertInstanceOf(Flux.class, response.getMessage());
		assertSame(cancelled, assertThrows(CancellationException.class,
				() -> chunks.blockLast(Duration.ofSeconds(2))));
		assertEquals(1, attempts.get());
	}

	@Test
	void wrappedCallLimitBypassesTheRetryPredicate() {
		var limit = new ModelCallLimitExceededException(1, 1, null, 1);
		var wrapped = new IllegalStateException("model request failed", limit);
		var retry = ModelRetryInterceptor.builder().initialDelay(0).retryableExceptionPredicate(error -> {
			throw new AssertionError("Exhausted budgets must bypass the retry predicate");
		}).build();
		var request = ModelRequest.builder().build();

		assertSame(limit, assertThrows(ModelCallLimitExceededException.class, () -> retry.interceptModel(request, r -> {
			throw wrapped;
		})));
		var response = retry.interceptModel(request, r -> ModelResponse.of(Flux.error(wrapped)));
		var chunks = assertInstanceOf(Flux.class, response.getMessage());
		assertSame(limit, assertThrows(ModelCallLimitExceededException.class,
				() -> chunks.blockLast(Duration.ofSeconds(2))));
	}

	@Test
	void testStreamingErrorAfterFirstChunkIsNotRetried() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(0)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			attemptCount.incrementAndGet();
			return ModelResponse.of(Flux.just(chatResponse("partial response"))
					.concatWith(Flux.error(new RuntimeException("I/O error after streaming started"))));
		};

		ModelResponse response = interceptor.interceptModel(ModelRequest.builder().build(), handler);

		assertInstanceOf(Flux.class, response.getMessage());
		@SuppressWarnings("unchecked")
		Flux<ChatResponse> responseFlux = (Flux<ChatResponse>) response.getMessage();
		List<ChatResponse> emittedResponses = new ArrayList<>();

		RuntimeException exception = assertThrows(RuntimeException.class,
				() -> responseFlux.doOnNext(emittedResponses::add).collectList().block(Duration.ofSeconds(2)));
		assertEquals(1, attemptCount.get(), "已经输出部分流式结果后不应该重试，避免重复输出");
		assertEquals(1, emittedResponses.size());
		assertEquals("partial response", emittedResponses.get(0).getResult().getOutput().getText());
		assertTrue(exception.getMessage().contains("I/O error after streaming started"));
	}

	@Test
	void testExponentialBackoff() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(100)
				.maxDelay(500)
				.backoffMultiplier(2.0)
				.build();

		long startTime = System.currentTimeMillis();
		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			int count = attemptCount.incrementAndGet();
			if (count < 3) {
				throw new RuntimeException("Connection timeout");
			}
			return ModelResponse.of(new AssistantMessage("Success"));
		};

		ModelRequest request = ModelRequest.builder().build();
		ModelResponse response = interceptor.interceptModel(request, handler);
		long duration = System.currentTimeMillis() - startTime;

		assertEquals(3, attemptCount.get());
		// First retry: 100ms, Second retry: 200ms, Total at least 300ms
		assertTrue(duration >= 300, "应该有指数退避延迟");
		assertTrue(duration < 1000, "延迟不应该太长");
	}

	@Test
	void testCustomRetryablePredicate() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(50)
				.retryableExceptionPredicate(e -> e.getMessage().contains("custom-retry"))
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);

		// Test custom retryable exceptions
		ModelCallHandler handler1 = req -> {
			attemptCount.incrementAndGet();
			throw new RuntimeException("custom-retry error");
		};

		ModelRequest request = ModelRequest.builder().build();

		assertThrows(RuntimeException.class, () -> {
			interceptor.interceptModel(request, handler1);
		});
		assertEquals(3, attemptCount.get(), "自定义可重试异常应该重试");

		// Test cannot be retried exception
		attemptCount.set(0);
		ModelCallHandler handler2 = req -> {
			attemptCount.incrementAndGet();
			throw new RuntimeException("other error");
		};

		assertThrows(RuntimeException.class, () -> {
			interceptor.interceptModel(request, handler2);
		});
		assertEquals(1, attemptCount.get(), "非自定义可重试异常应该不重试");
	}

	@Test
	void testMaxDelayLimit() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(4)
				.initialDelay(100)
				.maxDelay(150)
				.backoffMultiplier(3.0)
				.build();

		long startTime = System.currentTimeMillis();
		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			int count = attemptCount.incrementAndGet();
			if (count < 4) {
				throw new RuntimeException("timeout");
			}
			return ModelResponse.of(new AssistantMessage("Success"));
		};

		ModelRequest request = ModelRequest.builder().build();
		interceptor.interceptModel(request, handler);
		long duration = System.currentTimeMillis() - startTime;

		// First retry: 100ms, Second retry: 150ms (limit), Third retry: 150ms (limit)
		// Total at least 400ms, but should not exceed 600ms
		assertTrue(duration >= 400, "应该有延迟");
		assertTrue(duration < 600, "maxDelay 应该生效");
	}

	@Test
	void testZeroDelay() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(0)
				.build();

		long startTime = System.currentTimeMillis();
		AtomicInteger attemptCount = new AtomicInteger(0);

		ModelCallHandler handler = request -> {
			int count = attemptCount.incrementAndGet();
			if (count < 3) {
				throw new RuntimeException("I/O error");
			}
			return ModelResponse.of(new AssistantMessage("Success"));
		};

		ModelRequest request = ModelRequest.builder().build();
		interceptor.interceptModel(request, handler);
		long duration = System.currentTimeMillis() - startTime;

		assertEquals(3, attemptCount.get());
		assertTrue(duration < 100, "零延迟应该快速重试");
	}

	@Test
	void testBuilderValidation() {
		assertThrows(IllegalArgumentException.class, () -> {
			ModelRetryInterceptor.builder().maxAttempts(0).build();
		}, "maxAttempts 必须 >= 1");

		assertThrows(IllegalArgumentException.class, () -> {
			ModelRetryInterceptor.builder().initialDelay(-1).build();
		}, "initialDelay 必须 >= 0");

		assertThrows(IllegalArgumentException.class, () -> {
			ModelRetryInterceptor.builder().maxDelay(-1).build();
		}, "maxDelay 必须 >= 0");

		assertThrows(IllegalArgumentException.class, () -> {
			ModelRetryInterceptor.builder().backoffMultiplier(0.5).build();
		}, "backoffMultiplier 必须 >= 1.0");
	}

	@Test
	void testRetryOnRetryableCauseWithNullMessage() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(0)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);
		ModelCallHandler handler = request -> {
			if (attemptCount.incrementAndGet() < 3) {
				throw new RuntimeException((String) null, new java.net.SocketTimeoutException());
			}
			return ModelResponse.of(new AssistantMessage("Success"));
		};

		ModelResponse response = interceptor.interceptModel(ModelRequest.builder().build(), handler);

		assertEquals(3, attemptCount.get());
		assertEquals("Success", ((AssistantMessage) response.getMessage()).getText());
	}

	@Test
	void testNoRetryOnNonRetryableExceptionWithNullMessage() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(3)
				.initialDelay(0)
				.build();

		AtomicInteger attemptCount = new AtomicInteger(0);
		ModelCallHandler handler = request -> {
			attemptCount.incrementAndGet();
			throw new RuntimeException();
		};

		assertThrows(RuntimeException.class, () -> {
			interceptor.interceptModel(ModelRequest.builder().build(), handler);
		});
		assertEquals(1, attemptCount.get());
	}

	@Test
	void preservesFinishReasonMetadataWhenStreamingRetryReturnsCompletedMessage() {
		ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
				.maxAttempts(2)
				.initialDelay(0)
				.build();
		AtomicInteger attempts = new AtomicInteger(0);
		var toolCall = new AssistantMessage.ToolCall("blocked-1", "function", "lookup", "{}");
		var revisedMessage = AssistantMessage.builder()
				.content("Filtered retry response")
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
				ChatResponseMetadata.builder()
						.id("retry-filtered-1")
						.model("retry-model")
						.usage(new DefaultUsage(10, 4, 14))
						.keyValue("provider-note", "internal raw payload")
						.build());

		ModelResponse response = interceptor.interceptModel(ModelRequest.builder().build(), request -> {
			if (attempts.incrementAndGet() == 1) {
				return ModelResponse.of(Flux.error(new RuntimeException("I/O error on streaming response")));
			}
			return ModelResponse.of(revisedMessage, providerResponse);
		});
		@SuppressWarnings("unchecked")
		Flux<ChatResponse> chunks = (Flux<ChatResponse>) response.getMessage();
		List<ChatResponse> results = chunks.collectList().block(Duration.ofSeconds(2));

		assertNotNull(results);
		assertEquals(2, attempts.get());
		assertEquals(1, results.size());
		ChatResponse completed = results.get(0);
		assertSame(revisedMessage, completed.getResult().getOutput());
		assertEquals("provider_guardrail", completed.getResult().getMetadata().getFinishReason());
		assertEquals(FinishReasonCategory.FILTERED, completed.getResult().getMetadata().getFinishReasonCategory());
		assertTrue(completed.getResult().getMetadata().getContentFilters().contains("safety"));
		assertFalse(completed.getResult().getMetadata().containsKey("raw-generation-note"));
		assertFalse(completed.getMetadata().containsKey("provider-note"));

		AssistantMessage finalized = FinishReasonMetadata.apply(completed.getResult().getOutput(),
				completed.getResult().getMetadata());
		assertFalse(finalized.hasToolCalls());
		assertEquals("provider_guardrail", finalized.getMetadata().get(FinishReasonMetadata.FINISH_REASON));
		assertEquals("FILTERED", finalized.getMetadata().get(FinishReasonMetadata.CATEGORY));
	}

	private ChatResponse chatResponse(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}
}
