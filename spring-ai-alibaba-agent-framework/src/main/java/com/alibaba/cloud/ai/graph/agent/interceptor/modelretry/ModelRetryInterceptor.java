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
package com.alibaba.cloud.ai.graph.agent.interceptor.modelretry;

import com.alibaba.cloud.ai.graph.agent.context.ContextWindowExceededException;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitExceededException;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import reactor.core.publisher.Flux;

/**
 * The model calls a retry interceptor to handle retryable exceptions such as network errors.
 * When a model call fails, it will be retried according to the configured retry policy until it succeeds or the maximum number of retries is reached.
 * Example:
 * <pre>
 * ModelRetryInterceptor interceptor = ModelRetryInterceptor.builder()
 *     .maxAttempts(3)
 *     .initialDelay(1000)
 *     .maxDelay(10000)
 *     .backoffMultiplier(2.0)
 *     .build();
 * </pre>
 */
public class ModelRetryInterceptor extends ModelInterceptor {

	private static final Logger log = LoggerFactory.getLogger(ModelRetryInterceptor.class);

	private final int maxAttempts;
	private final long initialDelay;
	private final long maxDelay;
	private final double backoffMultiplier;
	private final Predicate<Exception> retryableExceptionPredicate;

	private ModelRetryInterceptor(Builder builder) {
		this.maxAttempts = builder.maxAttempts;
		this.initialDelay = builder.initialDelay;
		this.maxDelay = builder.maxDelay;
		this.backoffMultiplier = builder.backoffMultiplier;
		this.retryableExceptionPredicate = builder.retryableExceptionPredicate;
	}

	public static Builder builder() {
		return new Builder();
	}

	@Override
	public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
		Exception lastException = null;
		long currentDelay = initialDelay;

		for (int attempt = 1; attempt <= maxAttempts; attempt++) {
			try {
				if (attempt > 1) {
					log.info("Retry model call, on the {}th attempt (out of {} attempts).", attempt, maxAttempts);
				}

				ModelResponse modelResponse = handler.call(request);
				Object messagePayload = modelResponse.getMessage();
				if (messagePayload instanceof Flux<?> responseFlux) {
					return ModelResponse.of(withStreamingRetry(request, handler, castChatResponseFlux(responseFlux), attempt, currentDelay));
				}
				if (!(messagePayload instanceof Message message)) {
					return modelResponse;
				}

				// Check if the response contains any exception information (exceptions captured from AgentLlmNode).
				if (message != null && message.getText() != null && message.getText().startsWith("Exception:")) {
					String exceptionText = message.getText();
					log.warn("The model call returned an exception message: {}", exceptionText);

					// For non-retryable exceptions, return immediately.
					if (!isRetryableExceptionMessage(exceptionText)) {
						return modelResponse;
					}

					// Extract anomaly information from the text and determine whether a retry is possible.
					if (attempt < maxAttempts) {
						lastException = new RuntimeException(exceptionText);
						// Wait and try again
						if (currentDelay > 0) {
							try {
								log.info("Retry after {} ms", currentDelay);
								Thread.sleep(currentDelay);
							} catch (InterruptedException e) {
								Thread.currentThread().interrupt();
								throw new RuntimeException("Retry interrupted", e);
							}
						}
						// Calculate the next delay time (exponential backoff)
						currentDelay = Math.min((long) (currentDelay * backoffMultiplier), maxDelay);
						continue;
					}

					log.error("The maximum number of retries has been reached {}, and the model call has failed.", maxAttempts);
					throw new RuntimeException("Model call failed, maximum number of retries reached:" + exceptionText);
				}

				// Successful response
				if (attempt > 1) {
					log.info("The model call succeeded after the {}th attempt.", attempt);
				}
				return modelResponse;

			} catch (Exception e) {
				RuntimeException terminal = findTerminalException(e);
				if (terminal != null) {
					throw terminal;
				}
				lastException = e;
				log.warn("Model call failed (attempted {}/{}): {}", attempt, maxAttempts, e.getMessage());

				if (attempt >= maxAttempts) {
					log.error("The maximum number of retries has been reached {}, and the model call has failed.", maxAttempts);
					throw new RuntimeException("Model call failed, maximum number of retries reached.", lastException);
				}

				// Determine if an exception can be retried.
				if (!retryableExceptionPredicate.test(e)) {
					log.warn("Exceptions cannot be retried and are thrown immediately: {}", e.getMessage());
					throw new RuntimeException("Model call failed (non-retryable exception)", e);
				}

				// Wait and try again
				if (currentDelay > 0) {
					try {
						log.info("Retry after {} ms", currentDelay);
						Thread.sleep(currentDelay);
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
						throw new RuntimeException("Retry interrupted", ie);
					}
				}

				// Calculate the next delay time (exponential backoff)
				currentDelay = Math.min((long) (currentDelay * backoffMultiplier), maxDelay);
			}
		}

		// All retries failed.
		throw new RuntimeException("Model call failed, maximum number of retries reached. " + maxAttempts, lastException);
	}

	private Flux<ChatResponse> withStreamingRetry(ModelRequest request, ModelCallHandler handler, Flux<ChatResponse> responseFlux,
			int attempt, long currentDelay) {
		return Flux.defer(() -> {
			AtomicBoolean chunkEmitted = new AtomicBoolean(false);
			return responseFlux.doOnNext(response -> chunkEmitted.set(true)).onErrorResume(error -> {
				if (chunkEmitted.get()) {
					// Retrying after partial output would duplicate chunks downstream.
					return Flux.error(error);
				}
				return retryStreamingModelCall(request, handler, attempt, currentDelay, error);
			});
		});
	}

	private Flux<ChatResponse> retryStreamingModelCall(ModelRequest request, ModelCallHandler handler, int failedAttempt,
			long currentDelay, Throwable error) {
		RuntimeException terminal = findTerminalException(error);
		if (terminal != null) {
			return Flux.error(terminal);
		}
		Exception exception = toException(error);
		log.warn("Streaming model call failed (attempted {}/{}): {}", failedAttempt, maxAttempts, exception.getMessage());

		if (failedAttempt >= maxAttempts) {
			log.error("The maximum number of retries has been reached {}, and the streaming model call has failed.", maxAttempts);
			return Flux.error(new RuntimeException("Model call failed, maximum number of retries reached.", exception));
		}

		if (!isRetryableStreamingException(exception)) {
			log.warn("Exceptions cannot be retried and are thrown immediately: {}", exception.getMessage());
			return Flux.error(new RuntimeException("Model call failed (non-retryable exception)", exception));
		}

		int nextAttempt = failedAttempt + 1;
		long nextDelay = nextDelay(currentDelay);
		return delay(currentDelay).thenMany(Flux.defer(() -> {
			log.info("Retry model call, on the {}th attempt (out of {} attempts).", nextAttempt, maxAttempts);
			try {
				ModelResponse retryResponse = handler.call(request);
				return toStreamingFlux(request, handler, retryResponse, nextAttempt, nextDelay);
			}
			catch (Exception retryError) {
				return retryStreamingModelCall(request, handler, nextAttempt, nextDelay, retryError);
			}
		}));
	}

	private Flux<ChatResponse> toStreamingFlux(ModelRequest request, ModelCallHandler handler, ModelResponse modelResponse,
			int attempt, long currentDelay) {
		Object messagePayload = modelResponse.getMessage();
		if (messagePayload instanceof Flux<?> responseFlux) {
			return withStreamingRetry(request, handler, castChatResponseFlux(responseFlux), attempt, currentDelay);
		}
		if (messagePayload instanceof Message message) {
			if (isExceptionMessage(message)) {
				return retryStreamingModelCall(request, handler, attempt, currentDelay,
						new RuntimeException(message.getText()));
			}
			if (message instanceof AssistantMessage assistantMessage) {
				var providerResponse = modelResponse.getChatResponse();
				var generations = List.of(new Generation(assistantMessage, copyFinishMetadata(providerResponse)));
				if (providerResponse != null && providerResponse.getMetadata() != null) {
					var metadata = providerResponse.getMetadata();
					// Keep the interceptor's selected message, not the original provider output.
					// Preserve response attribution and usage without replaying raw provider payloads.
					var attributed = ChatResponseMetadata.builder()
							.id(metadata.getId())
							.model(metadata.getModel());
					if (metadata.getUsage() != null) {
						attributed.usage(metadata.getUsage());
					}
					return Flux.just(new ChatResponse(generations, attributed.build()));
				}
				return Flux.just(new ChatResponse(generations));
			}
		}
		return Flux.error(new IllegalStateException(
				"Streaming model call returned unsupported response type: " + responseTypeName(messagePayload)));
	}

	private static ChatGenerationMetadata copyFinishMetadata(ChatResponse providerResponse) {
		if (providerResponse == null || providerResponse.getResult() == null
				|| providerResponse.getResult().getMetadata() == null) {
			return ChatGenerationMetadata.NULL;
		}
		var source = providerResponse.getResult().getMetadata();
		String finishReason = source.getFinishReason();
		FinishReasonCategory category = source.getFinishReasonCategory();
		var contentFilters = source.getContentFilters();
		boolean hasContentFilters = contentFilters != null && !contentFilters.isEmpty();
		if (finishReason == null && (category == null || category == FinishReasonCategory.UNSPECIFIED)
				&& !hasContentFilters) {
			return ChatGenerationMetadata.NULL;
		}
		var builder = ChatGenerationMetadata.builder();
		if (finishReason != null) {
			builder.finishReason(finishReason);
		}
		if (category != null && category != FinishReasonCategory.UNSPECIFIED) {
			builder.finishReasonCategory(category);
		}
		if (hasContentFilters) {
			builder.contentFilters(contentFilters);
		}
		return builder.build();
	}

	@SuppressWarnings("unchecked")
	private Flux<ChatResponse> castChatResponseFlux(Flux<?> responseFlux) {
		return (Flux<ChatResponse>) responseFlux;
	}

	private Flux<ChatResponse> delay(long currentDelay) {
		if (currentDelay <= 0) {
			return Flux.empty();
		}
		return Flux.<ChatResponse>empty().delaySubscription(Duration.ofMillis(currentDelay));
	}

	private long nextDelay(long currentDelay) {
		return Math.min((long) (currentDelay * backoffMultiplier), maxDelay);
	}

	// Advisors can wrap cancellation or an exhausted budget before it reaches the retry policy.
	private static RuntimeException findTerminalException(Throwable error) {
		for (Throwable cause : ExceptionUtils.getThrowableList(error)) {
			if (cause instanceof CancellationException || cause instanceof ContextWindowExceededException
					|| cause instanceof ModelCallLimitExceededException) {
				return (RuntimeException) cause;
			}
		}
		return null;
	}

	private Exception toException(Throwable error) {
		if (error instanceof Exception exception) {
			return exception;
		}
		return new RuntimeException(error);
	}

	private boolean isExceptionMessage(Message message) {
		return message != null && isExceptionMessageText(message.getText());
	}

	private boolean isExceptionMessageText(String text) {
		return text != null && text.startsWith("Exception:");
	}

	private boolean isRetryableStreamingException(Exception exception) {
		String message = exception.getMessage();
		if (isExceptionMessageText(message)) {
			return isRetryableExceptionMessage(message);
		}
		return retryableExceptionPredicate.test(exception);
	}

	private String responseTypeName(Object messagePayload) {
		return messagePayload != null ? messagePayload.getClass().getName() : "null";
	}

	/**
	 * Determine if the exception message indicates a retryable error.
	 */
	private boolean isRetryableExceptionMessage(String exceptionText) {
		String lowerText = exceptionText.toLowerCase();
		return lowerText.contains("i/o error") ||
				lowerText.contains("remote host terminated") ||
				lowerText.contains("connection") ||
				lowerText.contains("timeout") ||
				lowerText.contains("network") ||
				lowerText.contains("handshake") ||
				lowerText.contains("socket");
	}

	@Override
	public String getName() {
		return "ModelRetry";
	}

	public static class Builder {
		private int maxAttempts = 3;
		private long initialDelay = 1000;
		private long maxDelay = 30000;
		private double backoffMultiplier = 2.0;
		private Predicate<Exception> retryableExceptionPredicate = Builder::isRetryableException;

		/**
		 * Set the maximum number of retries (including the first call).
		 * @param maxAttempts The maximum number of attempts must be >= 1.
		 */
		public Builder maxAttempts(int maxAttempts) {
			if (maxAttempts < 1) {
				throw new IllegalArgumentException("maxAttempts must be greater than or equal to 1");
			}
			this.maxAttempts = maxAttempts;
			return this;
		}

		/**
		 * Set the initial retry delay (milliseconds).
		 * @param initialDelay Initial delay time, in milliseconds
		 */
		public Builder initialDelay(long initialDelay) {
			if (initialDelay < 0) {
				throw new IllegalArgumentException("initialDelay must be greater than or equal to 0.");
			}
			this.initialDelay = initialDelay;
			return this;
		}

		/**
		 * Set the maximum retry delay (milliseconds).
		 * @param maxDelay Maximum delay time, in milliseconds
		 */
		public Builder maxDelay(long maxDelay) {
			if (maxDelay < 0) {
				throw new IllegalArgumentException("maxDelay must be greater than or equal to 0.");
			}
			this.maxDelay = maxDelay;
			return this;
		}

		/**
		 * Set the backoff factor (the multiplier for the delay time on each retry).
		 * @param backoffMultiplier The retreat factor must be >= 1.0
		 */
		public Builder backoffMultiplier(double backoffMultiplier) {
			if (backoffMultiplier < 1.0) {
				throw new IllegalArgumentException("The backoffMultiplier must be >= 1.0");
			}
			this.backoffMultiplier = backoffMultiplier;
			return this;
		}

		/**
		 * Configure custom retryable exception handling logic
		 * @param predicate Exception detection function
		 */
		public Builder retryableExceptionPredicate(Predicate<Exception> predicate) {
			this.retryableExceptionPredicate = predicate;
			return this;
		}

		public ModelRetryInterceptor build() {
			return new ModelRetryInterceptor(this);
		}

		/**
		 * Default retryable exception handling logic
		 */
		private static boolean isRetryableException(Exception e) {
			String message = e.getMessage();
			if (message != null) {
				String lowerMessage = message.toLowerCase();

				// Network-related exceptions
				if (lowerMessage.contains("i/o error") ||
						lowerMessage.contains("remote host terminated") ||
						lowerMessage.contains("connection") ||
						lowerMessage.contains("timeout") ||
						lowerMessage.contains("handshake") ||
						lowerMessage.contains("socket")) {
					return true;
				}
			}

			// Spring WebClient related exceptions
			if (e.getClass().getName().contains("ResourceAccessException") ||
					e.getClass().getName().contains("WebClientRequestException")) {
				return true;
			}

			// Check the exception type and its cause chain
			Throwable cause = e;
			while (cause != null) {
				String causeClassName = cause.getClass().getName();
				if (causeClassName.contains("IOException") ||
						causeClassName.contains("SocketException") ||
						causeClassName.contains("ConnectException") ||
						causeClassName.contains("TimeoutException") ||
						causeClassName.contains("SSLException")) {
					return true;
				}
				cause = cause.getCause();
			}

			return false;
		}
	}
}
