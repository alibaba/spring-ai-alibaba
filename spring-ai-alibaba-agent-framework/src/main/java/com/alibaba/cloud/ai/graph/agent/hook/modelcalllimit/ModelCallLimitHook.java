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
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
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
import java.util.concurrent.CompletableFuture;

/**
 * Hook that tracks and limits model call counts.
 *
 * This hook monitors the number of model calls made during agent execution and can
 * terminate the agent when specified limits are reached. The run limit counts model
 * calls in the current agent invocation. The thread limit counts model calls across
 * invocations that share the same thread and requires the agent to be configured with a
 * saver so state is restored. Counters are keyed by agent name and hook name, and
 * ReactAgent sets that agent name on its hooks, so agents do not share counters.
 */
@HookPositions({HookPosition.BEFORE_MODEL, HookPosition.AFTER_MODEL})
public class ModelCallLimitHook extends ModelHook {

	private static final String THREAD_COUNT_KEY_PREFIX = "__model_call_limit_thread_count__";
	private static final String RUN_COUNT_KEY_PREFIX = "__model_call_limit_run_count__";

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

	@Override
	public CompletableFuture<Map<String, Object>> beforeModel(OverAllState state, RunnableConfig config) {
		long threadCount = state.<Number>value(getThreadCountKey()).map(Number::longValue).orElse(0L);
		long runCount = runCount(state);
		if ((threadLimit != null && threadCount >= threadLimit) || (runLimit != null && runCount >= runLimit)) {
			if (exitBehavior == ExitBehavior.ERROR) {
				throw new ModelCallLimitExceededException(
						(int) Math.min(threadCount, Integer.MAX_VALUE),
						(int) Math.min(runCount, Integer.MAX_VALUE),
						threadLimit,
						runLimit
				);
			}
			else if (exitBehavior == ExitBehavior.END) {
				// Add message indicating limit was exceeded and jump to end.
				return CompletableFuture.completedFuture(limitExceededUpdates(threadCount, runCount));
			}
		}

		return CompletableFuture.completedFuture(Map.of());
	}

	@Override
	public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
		long threadCount = state.<Number>value(getThreadCountKey()).map(Number::longValue).orElse(0L);
		long runCount = runCount(state);
		long proposedThreadCount = threadCount + 1;
		long proposedRunCount = runCount + 1;
		// Unreachable today: beforeModel already rejects counts at the limit and this hook adds
		// exactly one per model call. Kept for symmetry with ToolCallLimitHook so a counter that
		// ever increments by more than one cannot silently overshoot a configured limit.
		if ((threadLimit != null && proposedThreadCount > threadLimit)
				|| (runLimit != null && proposedRunCount > runLimit)) {
			return CompletableFuture.completedFuture(limitExceeded(proposedThreadCount, proposedRunCount));
		}

		return CompletableFuture.completedFuture(Map.of(
				getThreadCountKey(), proposedThreadCount,
				getRunCountKey(), Map.of("executionId", executionId(state), "count", proposedRunCount)));
	}

	private String executionId(OverAllState state) {
		return state.<String>value(GraphLifecycleListener.EXECUTION_ID_KEY).orElse("");
	}

	private long runCount(OverAllState state) {
		Map<?, ?> counter = state.<Map<?, ?>>value(getRunCountKey()).orElse(Map.of());
		if (executionId(state).equals(counter.get("executionId")) && counter.get("count") instanceof Number count) {
			return count.longValue();
		}
		return 0;
	}

	private Map<String, Object> limitExceeded(long threadCount, long runCount) {
		if (exitBehavior == ExitBehavior.ERROR) {
			throw new ModelCallLimitExceededException((int) Math.min(threadCount, Integer.MAX_VALUE),
					(int) Math.min(runCount, Integer.MAX_VALUE), threadLimit, runLimit);
		}

		return limitExceededUpdates(threadCount, runCount);
	}

	private Map<String, Object> limitExceededUpdates(long threadCount, long runCount) {
		AssistantMessage answer = new AssistantMessage(
				buildLimitExceededMessage(threadCount, runCount, threadLimit, runLimit));

		List<Message> messages = new ArrayList<>();
		messages.add(answer);

		Map<String, Object> updates = new HashMap<>();
		updates.put("messages", messages);
		updates.put("jump_to", JumpTo.end);
		// Same as ToolCallLimitHook: ReactAgent#extractAssistantMessage prefers the configured
		// output key, so a state restored from a checkpoint would otherwise still expose the
		// previous invocation's answer instead of the limit message.
		ReactAgent agent = getAgent();
		if (agent != null && agent.getOutputKey() != null && !agent.getOutputKey().isEmpty()) {
			updates.put(agent.getOutputKey(), answer);
		}
		return updates;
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
