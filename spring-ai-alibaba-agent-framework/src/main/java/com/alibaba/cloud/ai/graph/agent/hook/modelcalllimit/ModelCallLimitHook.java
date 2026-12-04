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

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import com.alibaba.cloud.ai.graph.agent.hook.ModelHook;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Hook that tracks and limits model call counts.
 *
 * This hook monitors the number of model calls made during agent execution
 * and can terminate the agent when specified limits are reached. It supports
 * both thread-level and run-level call counting with configurable exit behaviors.
 *
 * The thread-level counter is kept in the graph state, so it survives across invocations
 * that share the same thread id, while the run-level counter is stamped with the execution
 * id and therefore restarts on every invocation.
 */
@HookPositions({HookPosition.BEFORE_MODEL, HookPosition.AFTER_MODEL})
public class ModelCallLimitHook extends ModelHook {

	private static final String THREAD_COUNT_KEY_PREFIX = "__model_call_limit_thread_count__";

	private static final String RUN_COUNT_KEY_PREFIX = "__model_call_limit_run_count__";

	private static final String EXECUTION_ID = "executionId";

	private static final String COUNT = "count";

	/**
	 * Fallback run identity for entry points that do not install
	 * {@link GraphLifecycleListener#EXECUTION_ID_KEY}, such as
	 * {@code CompiledGraph#invoke(OverAllState, RunnableConfig)}. The config is rebuilt for
	 * every invocation, so this value is run-scoped by construction.
	 */
	private static final String FALLBACK_EXECUTION_ID_CONTEXT_KEY = "__model_call_limit_execution_id__";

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

	private String getThreadCountKey() {
		return THREAD_COUNT_KEY_PREFIX + getAgentName() + "_" + getName();
	}

	private String getRunCountKey() {
		return RUN_COUNT_KEY_PREFIX + getAgentName() + "_" + getName();
	}

	private String executionId(OverAllState state, RunnableConfig config) {
		return state.<String>value(GraphLifecycleListener.EXECUTION_ID_KEY)
			.orElseGet(() -> (String) config.context()
				.computeIfAbsent(FALLBACK_EXECUTION_ID_CONTEXT_KEY, key -> UUID.randomUUID().toString()));
	}

	private long threadCount(OverAllState state) {
		return state.<Number>value(getThreadCountKey()).map(Number::longValue).orElse(0L);
	}

	private long runCount(OverAllState state, RunnableConfig config) {
		Map<?, ?> counter = state.<Map<?, ?>>value(getRunCountKey()).orElse(Map.of());
		if (executionId(state, config).equals(counter.get(EXECUTION_ID)) && counter.get(COUNT) instanceof Number count) {
			return count.longValue();
		}
		return 0;
	}

	@Override
	public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
		// Read current counts from state
		long threadModelCallCount = threadCount(state);
		long runModelCallCount = runCount(state, config);

		// Check if limits are already exceeded (before making the call)
		boolean threadLimitExceeded = threadLimit != null && threadModelCallCount >= threadLimit;
		boolean runLimitExceeded = runLimit != null && runModelCallCount >= runLimit;

		if (threadLimitExceeded || runLimitExceeded) {
			if (exitBehavior == ExitBehavior.ERROR) {
				throw new ModelCallLimitExceededException(
						(int) Math.min(threadModelCallCount, Integer.MAX_VALUE),
						(int) Math.min(runModelCallCount, Integer.MAX_VALUE),
						threadLimit,
						runLimit
				);
			}
			else if (exitBehavior == ExitBehavior.END) {
				// Add message indicating limit was exceeded and jump to end
				String message = buildLimitExceededMessage(
						threadModelCallCount,
						runModelCallCount,
						threadLimit,
						runLimit
				);

				AssistantMessage answer = new AssistantMessage(message);
				List<Message> messages = new ArrayList<>();
				messages.add(answer);

				Map<String, Object> updates = new HashMap<>();
				updates.put("messages", messages);
				updates.put("jump_to", JumpTo.end);
				// Mirror ToolCallLimitHook: callers read the answer from the agent output
				// key, so leaving it untouched returns the previous turn's answer.
				if (getAgent() != null && getAgent().getOutputKey() != null && !getAgent().getOutputKey().isEmpty()) {
					updates.put(getAgent().getOutputKey(), answer);
				}
				return CompletableFuture.completedFuture(updates);
			}
		}

		return CompletableFuture.completedFuture(Map.of());
	}

	@Override
	public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
		// Increment counters after the model call. The thread counter is returned as a
		// state update so that it is persisted with the thread checkpoint; the run
		// counter is stamped with the execution id so that it restarts on the next
		// invocation.
		long threadModelCallCount = threadCount(state) + 1;
		long runModelCallCount = runCount(state, config) + 1;

		return CompletableFuture.completedFuture(Map.of(
				getThreadCountKey(), threadModelCallCount,
				getRunCountKey(), Map.of(EXECUTION_ID, executionId(state, config), COUNT, runModelCallCount)));
	}

	private String buildLimitExceededMessage(long threadCount, long runCount, Integer threadLimit, Integer runLimit) {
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
