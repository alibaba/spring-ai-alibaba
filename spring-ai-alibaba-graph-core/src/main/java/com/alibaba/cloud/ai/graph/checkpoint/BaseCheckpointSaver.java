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
package com.alibaba.cloud.ai.graph.checkpoint;

import com.alibaba.cloud.ai.graph.RunnableConfig;

import java.util.Collection;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;

import static java.util.Optional.ofNullable;

public interface BaseCheckpointSaver {

	/** False when an enclosing runtime exclusively owns resumption of this graph. */
	default boolean supportsIndependentResume() {
		return true;
	}

	/**
	 * Thread used when a {@link RunnableConfig} carries no thread id. Every such call
	 * reads and writes the same checkpoints, so applications serving more than one
	 * conversation must set {@link RunnableConfig#threadId()} explicitly.
	 */
	String THREAD_ID_DEFAULT = "$default";
	String CHECKPOINTS_NUM_RETAINED = "checkpoints.numRetained";

	default Optional<Checkpoint> getLast(LinkedList<Checkpoint> checkpoints, RunnableConfig config) {
		return (checkpoints.isEmpty()) ? Optional.empty() : ofNullable(checkpoints.peek());
	}

	default Optional<Integer> checkpointsNumRetained(RunnableConfig config) {
		return config.metadata(CHECKPOINTS_NUM_RETAINED).map(value -> {
			if (value instanceof Number number) {
				return number.intValue();
			}
			if (value instanceof String text) {
				return Integer.parseInt(text);
			}
			throw new IllegalArgumentException(
					"checkpoints.numRetained must be a number or numeric string, got: " + value.getClass().getName());
		}).filter(value -> value > 0);
	}

	default void retainLatestCheckpoints(LinkedList<Checkpoint> checkpoints, RunnableConfig config) {
		checkpointsNumRetained(config).ifPresent(numRetained -> {
			while (checkpoints.size() > numRetained) {
				checkpoints.removeLast();
			}
		});
	}

	Collection<Checkpoint> list(RunnableConfig config);

	Optional<Checkpoint> get(RunnableConfig config);

	RunnableConfig put(RunnableConfig config, Checkpoint checkpoint) throws Exception;

	/**
	 * Appends {@code checkpoint} only if the current latest checkpoint for the thread is
	 * still {@code expectedCheckpointId}. Implementations that support conditional
	 * writes must evaluate the condition atomically with the append; the default falls
	 * back to an unconditional {@link #put} for savers that do not override it.
	 * Implementations that support conditional writes always append; a checkpoint id
	 * selector in {@code config} is not treated as a replacement target. For these
	 * implementations, {@code null} {@code expectedCheckpointId} requires the thread
	 * to have no active latest checkpoint.
	 * @param config the thread to append to
	 * @param expectedCheckpointId the id of the latest checkpoint this append was based on,
	 * or {@code null} to require no active latest checkpoint
	 * @param checkpoint the checkpoint to append
	 * @return the config carrying the new checkpoint id
	 * @throws IllegalStateException if the latest checkpoint no longer matches
	 * {@code expectedCheckpointId}
	 */
	default RunnableConfig putIfLatest(RunnableConfig config, String expectedCheckpointId, Checkpoint checkpoint)
			throws Exception {
		return put(config, checkpoint);
	}

	Tag release(RunnableConfig config) throws Exception;

	/**
	 * Identifies the checkpoint namespace for coordinating executions within this JVM.
	 * Savers backed by the same storage can return a shared value.
	 */
	default Object executionScope() {
		return this;
	}

	/**
	 * Acquires a backend lease for a durable execution. Implementations may use it
	 * to coordinate across process boundaries. The caller releases the lease on
	 * completion, failure or cancellation.
	 * @param config the thread to lock
	 * @return the lease
	 * @throws Exception if the backend cannot acquire the lease
	 */
	default ExecutionLease acquireExecutionLease(RunnableConfig config) throws Exception {
		return () -> { };
	}

	@FunctionalInterface
	interface ExecutionLease extends AutoCloseable {

		default RunnableConfig configure(RunnableConfig config) {
			return config;
		}

		@Override
		void close();

	}

	record Tag(String threadId, Collection<Checkpoint> checkpoints) {
		public Tag(String threadId, Collection<Checkpoint> checkpoints) {
			this.threadId = threadId;
			this.checkpoints = ofNullable(checkpoints).map(List::copyOf).orElseGet(List::of);
		}
	}

}
