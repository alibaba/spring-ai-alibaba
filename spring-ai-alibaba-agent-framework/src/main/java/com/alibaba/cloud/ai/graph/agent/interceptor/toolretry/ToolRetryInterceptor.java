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
package com.alibaba.cloud.ai.graph.agent.interceptor.toolretry;

import com.alibaba.cloud.ai.graph.agent.AgentTool;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Tool interceptor that automatically retries failed tool calls with configurable backoff.
 *
 * Supports retrying on specific exceptions and exponential backoff.
 *
 * Example:
 * ToolRetryInterceptor interceptor = ToolRetryInterceptor.builder()
 *     .maxAttempts(3)
 *     .excludedToolNames(Set.of("send_email", "append_file"))
 *     .backoffFactor(2.0)
 *     .initialDelay(1000)
 *     .build();
 */
public class ToolRetryInterceptor extends ToolInterceptor {

	private static final Logger log = LoggerFactory.getLogger(ToolRetryInterceptor.class);

	private final int maxAttempts;
	private final Set<String> toolNames;
	private final Set<String> excludedToolNames;
	private final Predicate<Exception> retryOn;
	private final OnFailureBehavior onFailure;
	private final Function<Exception, String> errorFormatter;
	private final double backoffFactor;
	private final long initialDelayMs;
	private final long maxDelayMs;
	private final boolean jitter;

	private ToolRetryInterceptor(Builder builder) {
		this.maxAttempts = builder.maxAttempts;
		this.toolNames = builder.toolNames != null ? new HashSet<>(builder.toolNames) : null;
		this.excludedToolNames = builder.excludedToolNames;
		this.retryOn = builder.retryOn;
		this.onFailure = builder.onFailure;
		this.errorFormatter = builder.errorFormatter;
		this.backoffFactor = builder.backoffFactor;
		this.initialDelayMs = builder.initialDelayMs;
		this.maxDelayMs = builder.maxDelayMs;
		this.jitter = builder.jitter;
	}

	public static Builder builder() {
		return new Builder();
	}

	@Override
	public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
		String toolName = request.getToolName();

		// Check if this tool should be retried
		if (excludedToolNames.contains(toolName) || (toolNames != null && !toolNames.contains(toolName))) {
			return handler.call(request);
		}

		Exception lastException = null;

		// maxAttempts counts the initial call plus retries and is always >= 1, so the tool is executed at least once and is never skipped.
		for (int attempt = 0; attempt < maxAttempts; attempt++) {
			try {
				ToolCallResponse response = handler.call(request);
				if (ToolCallResponse.SUCCESS_STATUS.equals(response.getStatus())) {
					return response;
				}
				// A non-success status is treated as a failure so it can be retried.
				String result = response.getResult() != null ? response.getResult() : "unknown error";
				throw new RuntimeException(result);
			}
			catch (AgentTool.Interrupted pause) {
				throw pause;
			}
			catch (Exception e) {
				lastException = e;

				// Check if we should retry this exception
				if (!retryOn.test(e)) {
					log.debug("Exception {} not configured for retry, re-throwing", e.getClass().getSimpleName());
					throw e;
				}

				// Last attempt failed: Stop the operation
				if (attempt >= maxAttempts - 1) {
					break;
				}

				// Calculate delay
				long delay = calculateDelay(attempt);
				log.warn("Tool '{}' failed (attempt {}/{}), retrying in {}ms: {}",
						toolName, attempt + 1, maxAttempts, delay, e.getMessage());

				try {
					Thread.sleep(delay);
				}
				catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					throw new RuntimeException("Retry interrupted", ie);
				}
			}
		}

		// All retries exhausted
		if (onFailure == OnFailureBehavior.RAISE) {
			throw new RuntimeException("Tool call failed after " + maxAttempts + " attempts", lastException);
		}
		else {
			// Return error message as tool response
			String errorMessage = errorFormatter != null
					? errorFormatter.apply(lastException)
					: "Tool call failed after " + maxAttempts + " attempts: " + lastException.getMessage();

			log.error("Tool '{}' failed after {} attempts: {}", toolName, maxAttempts, lastException.getMessage());
			return ToolCallResponse.of(request.getToolCallId(), request.getToolName(), errorMessage);
		}
	}

	private long calculateDelay(int retryNumber) {
		long delay = (long) (initialDelayMs * Math.pow(backoffFactor, retryNumber));
		delay = Math.min(delay, maxDelayMs);

		if (jitter) {
			// Add random jitter ±25%
			double jitterFactor = 0.75 + (Math.random() * 0.5);
			delay = (long) (delay * jitterFactor);
		}

		return delay;
	}

	@Override
	public String getName() {
		return "ToolRetry";
	}

	public enum OnFailureBehavior {
		RAISE,
		RETURN_MESSAGE
	}

	public static class Builder {
		// Total number of attempts including the first call.
		private int maxAttempts = 3;
		private Set<String> toolNames;
		private Set<String> excludedToolNames = new HashSet<>();
		private Predicate<Exception> retryOn = e -> true; // Retry on all exceptions by default
		private OnFailureBehavior onFailure = OnFailureBehavior.RETURN_MESSAGE;
		private Function<Exception, String> errorFormatter;
		private double backoffFactor = 2.0;
		private long initialDelayMs = 1000;
		private long maxDelayMs = 60000;
		private boolean jitter = true;

		/**
		 * Set the maximum number of attempts, including the first call. Must be >= 1.
		 * @param maxAttempts total attempts (initial call plus retries)
		 */
		public Builder maxAttempts(int maxAttempts) {
			if (maxAttempts < 1) {
				throw new IllegalArgumentException("maxAttempts must be >= 1");
			}
			this.maxAttempts = maxAttempts;
			return this;
		}

		/**
		 * Set the maximum number of retries (excluding the first call).
		 * @param maxRetries number of retries; total attempts will be {@code maxRetries + 1}
		 * @deprecated use {@link #maxAttempts(int)} instead, which counts the initial call
		 */
		@Deprecated
		public Builder maxRetries(int maxRetries) {
			if (maxRetries < 0) {
				throw new IllegalArgumentException("maxRetries must be >= 0");
			}
			this.maxAttempts = maxRetries + 1;
			return this;
		}

		public Builder toolNames(Set<String> toolNames) {
			this.toolNames = toolNames;
			return this;
		}

		public Builder toolName(String toolName) {
			if (this.toolNames == null) {
				this.toolNames = new HashSet<>();
			}
			this.toolNames.add(toolName);
			return this;
		}

		/**
		 * Skip retries for the named tools, for example tools with non-idempotent side effects.
		 * Exclusions take precedence over {@link #toolNames(Set)} and {@link #toolName(String)}.
		 * Excluded tools are called once and their response or exception is passed through.
		 * @param excludedToolNames tool names to exclude from retries
		 * @return this builder
		 */
		public Builder excludedToolNames(Set<String> excludedToolNames) {
			this.excludedToolNames = new HashSet<>(excludedToolNames);
			return this;
		}

		@SafeVarargs
		public final Builder retryOn(Class<? extends Exception>... exceptionTypes) {
			Set<Class<? extends Exception>> types = new HashSet<>(Arrays.asList(exceptionTypes));
			this.retryOn = e -> {
				for (Class<? extends Exception> type : types) {
					if (type.isInstance(e)) {
						return true;
					}
				}
				return false;
			};
			return this;
		}

		public Builder retryOn(Predicate<Exception> predicate) {
			this.retryOn = predicate;
			return this;
		}

		public Builder onFailure(OnFailureBehavior behavior) {
			this.onFailure = behavior;
			return this;
		}

		public Builder errorFormatter(Function<Exception, String> formatter) {
			this.errorFormatter = formatter;
			this.onFailure = OnFailureBehavior.RETURN_MESSAGE;
			return this;
		}

		public Builder backoffFactor(double backoffFactor) {
			this.backoffFactor = backoffFactor;
			return this;
		}

		public Builder initialDelay(long initialDelayMs) {
			this.initialDelayMs = initialDelayMs;
			return this;
		}

		public Builder maxDelay(long maxDelayMs) {
			this.maxDelayMs = maxDelayMs;
			return this;
		}

		public Builder jitter(boolean jitter) {
			this.jitter = jitter;
			return this;
		}

		public ToolRetryInterceptor build() {
			return new ToolRetryInterceptor(this);
		}
	}
}

