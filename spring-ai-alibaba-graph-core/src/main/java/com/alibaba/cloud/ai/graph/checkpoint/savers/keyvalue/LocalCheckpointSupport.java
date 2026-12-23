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
package com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver.ExecutionLease;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.KeyValueCheckpointStorage.LegacyThread;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;

import java.time.Duration;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;

import io.micrometer.core.instrument.MeterRegistry;

/** Adapter between the legacy saver API and the optional local checkpoint protocol. */
public final class LocalCheckpointSupport implements KeyValueCheckpointStorage.Owner {

	private final BaseCheckpointSaver saver;

	private final LocalCheckpointDatabase database;

	private final StateSerializer serializer;

	private final BiFunction<CheckpointKeyValueDatabase.Txn, String, LegacyThread> legacy;

	private final Function<RunnableConfig, String> threadName;

	private final KeyValueCheckpointStorage inline;

	public LocalCheckpointSupport(BaseCheckpointSaver saver, LocalCheckpointDatabase database,
			StateSerializer serializer, BiFunction<CheckpointKeyValueDatabase.Txn, String, LegacyThread> legacy) {
		this(saver, database, serializer, legacy,
				config -> config.threadId().orElse(BaseCheckpointSaver.THREAD_ID_DEFAULT));
	}

	/** Lets the saver decide which thread a configuration addresses. */
	public LocalCheckpointSupport(BaseCheckpointSaver saver, LocalCheckpointDatabase database,
			StateSerializer serializer, BiFunction<CheckpointKeyValueDatabase.Txn, String, LegacyThread> legacy,
			Function<RunnableConfig, String> threadName) {
		this.saver = saver;
		this.database = database;
		this.serializer = serializer;
		this.legacy = legacy;
		this.threadName = threadName;
		this.inline = new KeyValueCheckpointStorage(this, database, null);
	}

	public KeyValueCheckpointStorage storage(CheckpointBlobStore blobStore) {
		if (blobStore == null) {
			return inline;
		}
		if (!(blobStore instanceof LocalCheckpointBlobStore local) || !local.sharesTransactionWith(database)) {
			throw new IllegalArgumentException("Checkpoint bodies must use the same local store as the saver");
		}
		return new KeyValueCheckpointStorage(this, database, local);
	}

	public LocalCheckpointBlobStore blobStore(String namespace) {
		return new LocalCheckpointBlobStore(database, namespace);
	}

	public LocalCheckpointBlobStore blobStore(String namespace, MeterRegistry meters, Duration snapshotLifetime) {
		return new LocalCheckpointBlobStore(database, namespace, meters, snapshotLifetime);
	}

	public Object executionScope() {
		return database.transactionScope();
	}

	public ExecutionLease acquireExecutionLease(RunnableConfig config) {
		return new KeyValueExecutionLease(this, database, threadName(config));
	}

	@Override
	public StateSerializer stateSerializer() {
		return serializer;
	}

	@Override
	public String threadName(RunnableConfig config) {
		return threadName.apply(config);
	}

	@Override
	public Optional<Integer> checkpointsNumRetained(RunnableConfig config) {
		return saver.checkpointsNumRetained(config);
	}

	@Override
	public void fence(CheckpointKeyValueDatabase.Txn tx, RunnableConfig config) {
		KeyValueExecutionLease.fence(this, tx, config, threadName(config));
	}

	@Override
	public LegacyThread legacyThread(CheckpointKeyValueDatabase.Txn tx, String thread) {
		return legacy.apply(tx, thread);
	}

}
