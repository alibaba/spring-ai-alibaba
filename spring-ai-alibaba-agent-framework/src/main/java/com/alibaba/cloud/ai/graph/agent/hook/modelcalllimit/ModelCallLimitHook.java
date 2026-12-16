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
package com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import com.alibaba.cloud.ai.graph.agent.hook.ModelHook;
import com.alibaba.cloud.ai.graph.agent.structured.StructuredOutputException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Hook that tracks and limits model call counts.
 *
 * This hook monitors the number of model calls made during agent execution
 * and can terminate the agent when specified limits are reached. It supports
 * both thread-level and run-level call counting with configurable exit behaviors.
 * A thread budget spans invocations when a checkpoint saver restores the same
 * thread. A run budget belongs to the current invocation only.
 * Structured output corrections and strategy fallbacks consume the same
 * budgets as the initial request, even if the final answer fails validation.
 */
@HookPositions({HookPosition.BEFORE_MODEL, HookPosition.AFTER_MODEL})
public class ModelCallLimitHook extends ModelHook {

	private static final String THREAD_COUNT_KEY = "__model_call_limit_thread_count__";
	private static final String RUN_COUNT_KEY = "__model_call_limit_run_count__";
	private static final String TURN_KEY = "__model_call_limit_turn__";
	private static final String FAILED_TURN_KEY = "__model_call_limit_failed_turn__";

	private final Integer threadLimit;
	private final Integer runLimit;
	private final ExitBehavior exitBehavior;

	private ModelCallLimitHook(Builder builder) {
		this.threadLimit = builder.threadLimit;
		this.runLimit = builder.runLimit;
		this.exitBehavior = builder.exitBehavior;
	}

	public static Builder builder() {
		return new Builder();
	}

	private String counterKey(String prefix) {
		return prefix + getAgentName() + "_" + getName();
	}

	@Override
	public Map<String, KeyStrategy> getKeyStrategys() {
		return threadLimit == null ? Map.of() : Map.of(counterKey(THREAD_COUNT_KEY), new ReplaceStrategy(),
				counterKey(FAILED_TURN_KEY), new ReplaceStrategy());
	}

	private int threadCount(OverAllState state) {
		return state.<Number>value(counterKey(THREAD_COUNT_KEY)).map(Number::intValue).orElse(0);
	}

	private int runCount(RunnableConfig config) {
		return (int) config.context().getOrDefault(counterKey(RUN_COUNT_KEY), 0);
	}

	@Override
	public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
		int runModelCallCount = runCount(config);
		int threadModelCallCount = threadLimit == null ? runModelCallCount : threadCount(state);

		var answer = checkLimit(threadModelCallCount, runModelCallCount);
		Map<String, Object> updates = new HashMap<>();
		if (state.value(counterKey(FAILED_TURN_KEY)).isPresent()) {
			updates.put(counterKey(FAILED_TURN_KEY), OverAllState.MARK_FOR_REMOVAL);
		}
		if (answer == null) {
			return CompletableFuture.completedFuture(updates);
		}
		updates.put("messages", List.of(answer));
		updates.put("jump_to", JumpTo.end);
		// A restored output key otherwise takes precedence over the new message.
		String outputKey = getAgent() == null ? null : getAgent().getOutputKey();
		if (outputKey != null && !outputKey.isEmpty()) {
			updates.put(outputKey, answer);
		}
		return CompletableFuture.completedFuture(updates);
	}

	private AssistantMessage checkLimit(int threadCalls, int runCalls) {
		if ((threadLimit == null || threadCalls < threadLimit) && (runLimit == null || runCalls < runLimit)) {
			return null;
		}
		if (exitBehavior == ExitBehavior.ERROR) {
			throw new ModelCallLimitExceededException(threadCalls, runCalls, threadLimit, runLimit);
		}
		return new AssistantMessage(buildLimitExceededMessage(threadCalls, runCalls));
	}

	public StructuredTurn startStructuredTurn(OverAllState state, RunnableConfig config) {
		int run = runCount(config);
		var turn = new StructuredTurn(threadLimit == null ? run : threadCount(state), run);
		config.context().put(counterKey(TURN_KEY), turn);
		return turn;
	}

	/** One model node may issue several requests before its after-model hook runs. */
	public final class StructuredTurn {

		private int threadCalls;
		private int runCalls;
		private boolean ended;
		private RuntimeException failure;

		private StructuredTurn(int threadCalls, int runCalls) {
			this.threadCalls = threadCalls;
			this.runCalls = runCalls;
		}

		/** Reserves a request or returns the terminal message for an exhausted END budget. */
		public AssistantMessage beforeRequest() {
			var limit = checkLimit(threadCalls, runCalls);
			if (limit != null) {
				ended = true;
				return limit;
			}
			threadCalls++;
			runCalls++;
			return null;
		}

		public boolean ended() {
			return ended;
		}

		// Retry interceptors may wrap a terminal failure. Leave unrelated errors untouched.
		public Map<String, Object> failed(RuntimeException error) {
			for (Throwable cause = error; cause != null; cause = cause.getCause()) {
				if (cause instanceof StructuredOutputException || cause instanceof ModelCallLimitExceededException) {
					this.failure = (RuntimeException) cause;
					break;
				}
			}
			if (failure == null) {
				throw error;
			}
			if (threadLimit == null) {
				throw failure;
			}
			// Resume starts at afterModel without the invocation context. Keep the failure
			// kind and counts in the checkpoint, never the exception or invalid response.
			return Map.of(counterKey(THREAD_COUNT_KEY), threadCalls, counterKey(FAILED_TURN_KEY),
					Map.of("limitExceeded", failure instanceof ModelCallLimitExceededException, "runCalls", runCalls));
		}
	}

	@Override
	public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
		var turn = (StructuredTurn) config.context().remove(counterKey(TURN_KEY));
		if (turn != null && turn.failure != null) {
			throw turn.failure;
		}
		var failed = state.<Map<String, Object>>value(counterKey(FAILED_TURN_KEY)).orElse(null);
		if (failed != null) {
			if (Boolean.TRUE.equals(failed.get("limitExceeded"))) {
				int run = ((Number) failed.get("runCalls")).intValue();
				throw new ModelCallLimitExceededException(threadCount(state), run, threadLimit, runLimit);
			}
			throw new StructuredOutputException("Cannot resume a failed structured output turn");
		}
		config.context().put(counterKey(RUN_COUNT_KEY), turn == null ? runCount(config) + 1 : turn.runCalls);
		Map<String, Object> updates = new HashMap<>();
		if (threadLimit != null) {
			updates.put(counterKey(THREAD_COUNT_KEY), turn == null ? threadCount(state) + 1 : turn.threadCalls);
		}
		if (turn != null && turn.ended) {
			updates.put("jump_to", JumpTo.end);
		}
		return CompletableFuture.completedFuture(updates);
	}

	private String buildLimitExceededMessage(int threadCount, int runCount) {
		List<String> exceededLimits = new ArrayList<>();
		if (threadLimit != null && threadCount >= threadLimit) {
			exceededLimits.add(String.format("thread limit (%d/%d)", threadCount, threadLimit));
		}
		if (runLimit != null && runCount >= runLimit) {
			exceededLimits.add(String.format("run limit (%d/%d)", runCount, runLimit));
		}
		return "Model call limits exceeded: " + String.join(", ", exceededLimits);
	}

	@Override
	public String getName() {
		return "ModelCallLimit";
	}

	@Override
	public List<JumpTo> canJumpTo() {
		if (exitBehavior == ExitBehavior.END) {
			return List.of(JumpTo.end);
		}
		return List.of();
	}

	public enum ExitBehavior {
		END,
		ERROR
	}

	public static class Builder {
		private Integer threadLimit;
		private Integer runLimit;
		private ExitBehavior exitBehavior = ExitBehavior.END;

		public Builder threadLimit(Integer threadLimit) {
			this.threadLimit = threadLimit;
			return this;
		}

		public Builder runLimit(Integer runLimit) {
			this.runLimit = runLimit;
			return this;
		}

		public Builder exitBehavior(ExitBehavior exitBehavior) {
			this.exitBehavior = exitBehavior;
			return this;
		}

		public ModelCallLimitHook build() {
			if (threadLimit == null && runLimit == null) {
				throw new IllegalArgumentException("At least one limit must be specified (threadLimit or runLimit)");
			}
			return new ModelCallLimitHook(this);
		}
	}
}
