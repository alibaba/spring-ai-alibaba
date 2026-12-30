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
package com.alibaba.cloud.ai.graph.checkpoint.savers;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.ManagedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.LocalCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.LocalCheckpointSupport;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.MemoryCheckpointDatabase;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.alibaba.cloud.ai.graph.utils.TryFunction;

import java.time.Duration;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.IntStream;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static java.lang.String.format;

public class MemorySaver implements ManagedCheckpointSaver {

	private static final Logger log = LoggerFactory.getLogger(MemorySaver.class);

	final Map<String, LinkedList<Checkpoint>> _checkpointsByThread = new HashMap<>();
	private final ReentrantLock _lock = new ReentrantLock();

	private final AtomicBoolean defaultThreadReported = new AtomicBoolean();

	private final LocalCheckpointSupport managed;

	/**
	 * Protected constructor for MemorySaver. Use {@link #builder()} to create instances.
	 */
	public MemorySaver() {
		this(new Builder());
	}

	private MemorySaver(Builder builder) {
		this.managed = builder.managedCheckpoints ? new LocalCheckpointSupport(this, new MemoryCheckpointDatabase(),
				builder.stateSerializer(), (tx, thread) -> null, this::threadName) : null;
	}

	/**
	 * Resolves the thread a configuration addresses. Calls without a thread id share
	 * {@link #THREAD_ID_DEFAULT}, so the first one is reported once per saver.
	 */
	private String threadName(RunnableConfig config) {
		var threadId = config.threadId();
		if (threadId.isPresent()) {
			return threadId.get();
		}
		if (defaultThreadReported.compareAndSet(false, true)) {
			log.warn("RunnableConfig has no threadId, so MemorySaver keeps its checkpoints under the shared thread '{}'. "
					+ "Every call without a threadId reads and replaces the same checkpoints. "
					+ "Set RunnableConfig.threadId to keep conversations apart. "
					+ "This is logged once for each MemorySaver.", THREAD_ID_DEFAULT);
		}
		return THREAD_ID_DEFAULT;
	}

	/**
	 * Creates a new builder for MemorySaver.
	 * @return a new Builder instance
	 */
	public static Builder builder() {
		return new Builder();
	}

	@Override
	public boolean managedCheckpointsEnabled() {
		return managed != null;
	}

	@Override
	public CheckpointStorage checkpointStorage(CheckpointBlobStore blobStore) {
		return requireManaged().storage(blobStore);
	}

	/** Creates a body store that participates in this saver's transactions. */
	public LocalCheckpointBlobStore checkpointBlobStore(String namespace) {
		return requireManaged().blobStore(namespace);
	}

	/** Creates a body store with a custom registry and snapshot lease duration. */
	public LocalCheckpointBlobStore checkpointBlobStore(String namespace, MeterRegistry registry,
			Duration snapshotLifetime) {
		return requireManaged().blobStore(namespace, registry, snapshotLifetime);
	}

	/**
	 * Removes expired archives that are no longer reachable from retained parent
	 * checkpoints.
	 */
	public int pruneArchivedThreads(Duration retention, int batchSize) {
		return requireManaged().storage(null).pruneArchivedThreads(retention, batchSize);
	}

	private LocalCheckpointSupport requireManaged() {
		if (managed == null) {
			throw new IllegalStateException("Enable managed checkpoints on MemorySaver first");
		}
		return managed;
	}

	@Override
	public boolean requiresExecutionLease(RunnableConfig config) {
		// Anonymous in-process calls, including nested graphs, share the default
		// memory thread. Keep their historical execution behavior.
		return config.threadId().isPresent();
	}

	@Override
	public ExecutionLease acquireExecutionLease(RunnableConfig config) throws Exception {
		if (managed == null || !requiresExecutionLease(config)) {
			return () -> { };
		}
		return managed.acquireExecutionLease(config);
	}

	protected LinkedList<Checkpoint> loadedCheckpoints(RunnableConfig config, LinkedList<Checkpoint> checkpoints)
			throws Exception {
		return checkpoints;
	}

	protected void insertedCheckpoint(RunnableConfig config, LinkedList<Checkpoint> checkpoints, Checkpoint checkpoint) throws Exception {
	}

	protected void updatedCheckpoint(RunnableConfig config, LinkedList<Checkpoint> checkpoints, Checkpoint checkpoint) throws Exception {
	}

	protected void releasedCheckpoints(RunnableConfig config, LinkedList<Checkpoint> checkpoints, Tag releaseTag) throws Exception {
	}

	protected final <T> T loadOrInitCheckpoints(RunnableConfig config,
			TryFunction<LinkedList<Checkpoint>, T, Exception> transformer) throws Exception {
		var threadId = threadName(config);
		_lock.lock();
		try {
			return transformer.tryApply(loadedCheckpoints(config, _checkpointsByThread.computeIfAbsent(threadId, k -> new LinkedList<>())));

		}
		finally {
			_lock.unlock();
		}
	}

	protected final Collection<Checkpoint> remove(String threadId) {
		return _checkpointsByThread.remove(Objects.requireNonNull(threadId));
	}

	@Override
	public final Collection<Checkpoint> list(RunnableConfig config) {
		if (managed != null) {
			return managed.storage(null).readHistory(config);
		}
		try {
			return loadOrInitCheckpoints(config, Collections::unmodifiableCollection);
		}
		catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public final Optional<Checkpoint> get(RunnableConfig config) {
		if (managed != null) {
			return managed.storage(null).readCheckpoint(config, null);
		}

		try {
			return loadOrInitCheckpoints(config, checkpoints -> {
				if (config.checkPointId().isPresent()) {
					return config.checkPointId()
							.flatMap(id -> checkpoints.stream()
									.filter(checkpoint -> checkpoint.getId().equals(id))
									.findFirst());
				}
				return getLast(checkpoints, config);

			});
		}
		catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public final RunnableConfig put(RunnableConfig config, Checkpoint checkpoint) throws Exception {
		if (managed != null) {
			return managed.storage(null).commitDirect(config, checkpoint);
		}

		return loadOrInitCheckpoints(config, checkpoints -> {

			if (config.checkPointId().isPresent()) { // Replace Checkpoint
				String checkPointId = config.checkPointId().get();
				int index = IntStream.range(0, checkpoints.size())
						.filter(i -> checkpoints.get(i).getId().equals(checkPointId))
						.findFirst()
						.orElseThrow(() -> (new NoSuchElementException(format("Checkpoint with id %s not found!", checkPointId))));
				checkpoints.set(index, checkpoint);
				retainLatestCheckpoints(checkpoints, config);
				updatedCheckpoint(config, checkpoints, checkpoint);
				return config;
			}

			checkpoints.push(checkpoint); // Add Checkpoint
			retainLatestCheckpoints(checkpoints, config);
			insertedCheckpoint(config, checkpoints, checkpoint);

			return RunnableConfig.builder(config)
					.checkPointId(checkpoint.getId())
					.build();

		});
	}

	@Override
	public final Tag release(RunnableConfig config) throws Exception {
		if (managed != null) {
			return managed.storage(null).release(config);
		}

		return loadOrInitCheckpoints(config, checkpoints -> {

			var threadId = threadName(config);

			var tag = new Tag(threadId, remove(threadId));

			releasedCheckpoints(config, checkpoints, tag);

			return tag;
		});
	}

	/**
	 * Builder class for MemorySaver.
	 */
	public static class Builder {

		private StateSerializer stateSerializer;

		private boolean managedCheckpoints = true;

		/**
		 * Configures the transactional checkpoint protocol, which is enabled by default.
		 * Pass {@code false} to use legacy mode.
		 */
		public Builder managedCheckpoints(boolean enabled) {
			this.managedCheckpoints = enabled;
			return this;
		}

		/** Sets the state serializer used in managed mode. */
		public Builder stateSerializer(StateSerializer stateSerializer) {
			this.stateSerializer = Objects.requireNonNull(stateSerializer, "stateSerializer");
			return this;
		}

		private StateSerializer stateSerializer() {
			return stateSerializer == null ? StateGraph.DEFAULT_JACKSON_SERIALIZER : stateSerializer;
		}

		/**
		 * Builds a new MemorySaver instance.
		 * @return a new MemorySaver instance
		 */
		public MemorySaver build() {
			return new MemorySaver(this);
		}
	}
}
