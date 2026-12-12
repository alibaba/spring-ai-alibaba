/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.agent.durable;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * A notification is a hint. A scan always re-reads the parent checkpoint and the child Turn.
 * Supply the application's durable index of active graph threads on every scan, including on boot.
 */
public record DurableWakeup(CompiledGraph graph, DurableAgent agent) {

	public Optional<NodeOutput> check(RunnableConfig parent) {
		return graph.getPendingInterruption(parent).flatMap(this::ready)
				.flatMap(id -> graph.invokeAndGetOutput(Map.of(), parent.withResumeIfPending(id)));
	}

	private Optional<String> ready(InterruptionMetadata pause) {
		var current = agent.pending(pause);
		if (current.isPresent() && agent.refresh(current.get()).status().terminal()) {
			return pause.interruptionId();
		}
		return pause.pendingInterruptions().stream().map(this::ready).flatMap(Optional::stream).findFirst();
	}

	public ScheduledFuture<?> watch(ScheduledExecutorService scheduler,
			Supplier<? extends Iterable<RunnableConfig>> parents, Duration interval, Consumer<Exception> onError) {
		return scheduler.scheduleWithFixedDelay(() -> {
			try {
				for (var parent : parents.get()) {
					try {
						check(parent);
					}
					catch (Exception ex) {
						onError.accept(ex);
					}
				}
			}
			catch (Exception ex) {
				onError.accept(ex);
			}
		}, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
	}
}
