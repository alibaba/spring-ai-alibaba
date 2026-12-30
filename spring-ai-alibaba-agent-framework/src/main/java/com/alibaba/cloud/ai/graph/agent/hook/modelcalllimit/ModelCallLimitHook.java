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
import com.alibaba.cloud.ai.graph.internal.node.DeferredNodeFailure;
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
 * Each request dispatched by the agent consumes one slot, including retries,
 * structured output corrections and fallbacks, even if the provider fails
 * or the final answer fails validation. Retries within a provider SDK are
 * outside the agent's control.
 */
@HookPositions({HookPosition.BEFORE_MODEL, HookPosition.AFTER_MODEL})
public class ModelCallLimitHook extends ModelHook {

	private static final String THREAD_COUNT_KEY = "__model_call_limit_thread_count__";
	private static final String RUN_COUNT_KEY = "__model_call_limit_run_count__";
	private static final String TURN_KEY = "__model_call_limit_turn__";
	private static final String RETRY_KEY = "__model_call_limit_retry__";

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
		return threadLimit == null ? Map.of(counterKey(TURN_KEY), new ReplaceStrategy())
				: Map.of(counterKey(THREAD_COUNT_KEY), new ReplaceStrategy(), counterKey(TURN_KEY), new ReplaceStrategy());
	}

	private int threadCount(OverAllState state) {
		var pending = state.<Map<String, Object>>value(counterKey(TURN_KEY));
		if (pending.isPresent()) {
			return ((Number) pending.get().get("threadCalls")).intValue();
		}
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
		if (state.value(counterKey(TURN_KEY)).isPresent()) {
			updates.put(counterKey(TURN_KEY), OverAllState.MARK_FOR_REMOVAL);
			if (threadLimit != null) {
				updates.put(counterKey(THREAD_COUNT_KEY), threadModelCallCount);
			}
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

	public StructuredTurn startStructuredTurn(OverAllState state, RunnableConfig config, Map<String, Object> updates) {
		// A fresh invocation clears this marker in beforeModel. A resume after
		// terminal validation or limit failure must not repeat the request.
		var pending = state.<Map<String, Object>>value(counterKey(TURN_KEY)).orElse(null);
		if (pending != null && pending.containsKey("limitExceeded")) {
			if (Boolean.TRUE.equals(pending.get("limitExceeded"))) {
				int failedRun = ((Number) pending.get("runCalls")).intValue();
				throw new ModelCallLimitExceededException(threadCount(state), failedRun, threadLimit, runLimit);
			}
			throw new StructuredOutputException("Cannot resume a failed structured output turn");
		}
		int run = runCount(config);
		var previous = (Counts) config.context().remove(counterKey(RETRY_KEY));
		var turn = previous == null ? new StructuredTurn(threadLimit == null ? run : threadCount(state), run)
				: new StructuredTurn(previous.threadCalls(), previous.runCalls());
		config.context().put(counterKey(TURN_KEY), turn);
		// The graph merges this update after consuming the stream. Even without
		// a thread limit, a resumed after-model hook must recognize an earlier turn.
		updates.put(counterKey(TURN_KEY), turn.checkpoint);
		return turn;
	}

	private record Counts(int threadCalls, int runCalls) {
	}

	/** One model node may issue several requests before its after-model hook runs. */
	public final class StructuredTurn {

		private int threadCalls;
		private int runCalls;
		private final Map<String, Object> checkpoint = new HashMap<>();

		private StructuredTurn(int threadCalls, int runCalls) {
			this.threadCalls = threadCalls;
			this.runCalls = runCalls;
			if (threadLimit != null) {
				checkpoint.put("threadCalls", threadCalls);
			}
		}

		/** Reserves a request or returns the terminal message for an exhausted END budget. */
		public AssistantMessage beforeRequest() {
			var limit = checkLimit(threadCalls, runCalls);
			if (limit != null) {
				checkpoint.put("ended", true);
				return limit;
			}
			threadCalls++;
			if (threadLimit != null) {
				checkpoint.put("threadCalls", threadCalls);
			}
			runCalls++;
			return null;
		}

		public boolean ended() {
			return Boolean.TRUE.equals(checkpoint.get("ended"));
		}

		public Exception streamFailed(Exception error) {
			if (error instanceof RuntimeException runtime) {
				return failed(runtime);
			}
			return runCalls == 0 ? error : deferFailure(error);
		}

		// Retry interceptors may wrap a terminal failure. Preserve other model errors.
		public RuntimeException failed(RuntimeException error) {
			RuntimeException failure = error;
			for (Throwable cause = error; cause != null; cause = cause.getCause()) {
				if (cause instanceof StructuredOutputException || cause instanceof ModelCallLimitExceededException) {
					failure = (RuntimeException) cause;
					break;
				}
			}
			if (runCalls == 0) {
				return failure;
			}
			return deferFailure(failure);
		}

		private DeferredNodeFailure deferFailure(Exception failure) {
			if (threadLimit != null && (failure instanceof StructuredOutputException
					|| failure instanceof ModelCallLimitExceededException)) {
				checkpoint.put("limitExceeded", failure instanceof ModelCallLimitExceededException);
				checkpoint.put("runCalls", runCalls);
			}
			Map<String, Object> writes = threadLimit == null ? Map.of() : Map.of(counterKey(TURN_KEY), checkpoint);
			return new DeferredNodeFailure(failure, Map.of(counterKey(RETRY_KEY), new Counts(threadCalls, runCalls)), writes);
		}
	}

	@Override
	public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
		var turn = (StructuredTurn) config.context().remove(counterKey(TURN_KEY));
		var pending = state.<Map<String, Object>>value(counterKey(TURN_KEY)).orElse(null);
		if (turn != null || pending == null) {
			config.context().put(counterKey(RUN_COUNT_KEY), turn == null ? runCount(config) + 1 : turn.runCalls);
		}
		Map<String, Object> updates = new HashMap<>();
		if (pending != null) {
			updates.put(counterKey(TURN_KEY), OverAllState.MARK_FOR_REMOVAL);
		}
		if (threadLimit != null) {
			updates.put(counterKey(THREAD_COUNT_KEY), pending == null ? threadCount(state) + 1 : threadCount(state));
		}
		if (turn != null ? turn.ended() : pending != null && Boolean.TRUE.equals(pending.get("ended"))) {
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
