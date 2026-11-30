/*
 * Copyright 2025-2026 the original author or authors.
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

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import reactor.core.Disposable;

/** Transactional checkpoint operations bound to a saver and its configured blob store. */
public interface CheckpointStorage {

	/** Whether this binding can manage references to external checkpoint bodies. */
	boolean supportsExternalCheckpoints();

	/** Whether both storages can publish a fork and protect its child links in one transaction. */
	boolean sharesTransactionWith(CheckpointStorage other);

	/** Opens a run-scoped lease that protects referenced body versions without reading them. */
	ReadLease openReadLease(boolean resume);

	boolean ownsReadLease(ReadLease lease);

	/** Reads an active checkpoint and pins any external references before returning it. */
	Optional<Checkpoint> readCheckpoint(RunnableConfig config, ReadLease lease);

	/** Reads the current head and pins any external references. */
	Optional<Checkpoint> readLatest(RunnableConfig config);

	/** Reads an exact fork source, including a retained checkpoint in an archived thread. */
	Optional<Checkpoint> readForkSource(RunnableConfig config);

	Collection<Checkpoint> readHistory(RunnableConfig config);

	HistoryPage readHistoryPage(RunnableConfig config, Long beforeSequence, int pageSize);

	/** Publishes the checkpoint and its references together. Honors the execution lease in the config. */
	RunnableConfig commit(Write write, ReadLease lease) throws Exception;

	/** Publishes all writes in dependency order in a shared transaction, or rolls back the entire fork. */
	void commitFork(List<ForkWrite> writes) throws Exception;

	/** Prunes expired archives while preserving checkpoints referenced by retained parents. */
	int pruneArchivedThreads(Duration retention, int batchSize) throws Exception;

	default Optional<GarbageCollector> garbageCollector() {
		return Optional.empty();
	}

	interface ReadLease extends CheckpointBlobStore.Reader, AutoCloseable {

		@Override
		void close();

	}

	/** Carries the expected storage revision on an update and the new bodies for the write. */
	record Write(RunnableConfig config, Checkpoint checkpoint, Map<String, byte[]> bodies, long encodedBytes) {
	}

	record ForkWrite(CheckpointStorage storage, Write write, boolean isolatedChild) {
	}

	record HistoryPage(List<Checkpoint> checkpoints, Long nextBeforeSequence) {
	}

	/** Body retention operations. Physical deletion is off until explicitly enabled. */
	interface GarbageCollector {

		void setDeletionEnabled(boolean enabled);

		Result collectGarbage(Duration grace, int batchSize);

		Disposable scheduleGarbageCollection(Duration interval, Duration grace, int batchSize);

		interface Result {

			boolean deletionEnabled();

			long candidates();

			long candidateBytes();

			long oldestCandidateSeconds();

			long deleted();

			long deletedBytes();

		}

	}

}
