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
package com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

record PostgresCheckpointStorage(PostgresSaver saver, PostgresCheckpointBlobStore blobs) implements CheckpointStorage {

	@Override
	public boolean supportsExternalCheckpoints() {
		return blobs != null;
	}

	@Override
	public boolean sharesTransactionWith(CheckpointStorage other) {
		return other instanceof PostgresCheckpointStorage postgres && saver.sharesDataSource(postgres.saver());
	}

	@Override
	public ReadLease openReadLease(boolean resume) {
		if (blobs == null) {
			throw new IllegalStateException("A PostgreSQL checkpoint read lease requires a blob store");
		}
		return blobs.openRunLease(resume);
	}

	@Override
	public boolean ownsReadLease(ReadLease lease) {
		return blobs != null && lease instanceof PostgresCheckpointBlobStore.ReadLease postgresLease
				&& blobs.ownsRunLease(postgresLease);
	}

	@Override
	public Optional<Checkpoint> readCheckpoint(RunnableConfig config, ReadLease lease) {
		var postgresLease = postgresLease(lease);
		return blobs == null ? saver.get(config) : saver.getPinned(config, blobs, postgresLease);
	}

	@Override
	public Optional<Checkpoint> readLatest(RunnableConfig config) {
		return saver.getLatest(config, blobs);
	}

	@Override
	public Optional<Checkpoint> readForkSource(RunnableConfig config) {
		return saver.getForkSource(config, blobs);
	}

	@Override
	public Collection<Checkpoint> readHistory(RunnableConfig config) {
		return blobs == null ? saver.list(config) : saver.listPinned(config, blobs);
	}

	@Override
	public HistoryPage readHistoryPage(RunnableConfig config, Long beforeSequence, int pageSize) {
		var page = saver.listPage(config, beforeSequence, pageSize, blobs);
		return new HistoryPage(page.checkpoints(), page.nextBeforeSequence());
	}

	@Override
	public RunnableConfig commit(Write write, ReadLease lease) throws Exception {
		var postgresLease = postgresLease(lease);
		if (blobs == null) {
			requireBlobStoreForExternalValues(write);
			return saver.put(write.config(), write.checkpoint());
		}
		return saver.putWithBlobs(write.config(), write.checkpoint(), blobs, write.bodies(), write.encodedBytes(),
				postgresLease);
	}

	@Override
	public void commitFork(List<ForkWrite> writes) throws Exception {
		var postgresWrites = new ArrayList<PostgresSaver.ForkWrite>(writes.size());
		for (var entry : writes) {
			if (!(entry.storage() instanceof PostgresCheckpointStorage postgres)) {
				throw new IllegalArgumentException("A PostgreSQL checkpoint fork requires PostgreSQL child savers");
			}
			var write = entry.write();
			postgres.requireBlobStoreForExternalValues(write);
			postgresWrites.add(new PostgresSaver.ForkWrite(postgres.saver(), write.config(), write.checkpoint(),
					postgres.blobs(), write.bodies(), write.encodedBytes(), entry.isolatedChild()));
		}
		saver.appendFork(postgresWrites);
	}

	@Override
	public int pruneArchivedThreads(Duration retention, int batchSize) throws SQLException {
		return saver.pruneArchivedThreads(retention, batchSize);
	}

	@Override
	public Optional<GarbageCollector> garbageCollector() {
		return Optional.ofNullable(blobs);
	}

	private void requireBlobStoreForExternalValues(Write write) {
		if (blobs == null && (write.checkpoint().hasExternalFormat() || !write.bodies().isEmpty())) {
			throw new IllegalArgumentException("External checkpoint values require a PostgreSQL blob store");
		}
	}

	private PostgresCheckpointBlobStore.ReadLease postgresLease(ReadLease lease) {
		if (lease == null) {
			return null;
		}
		if (blobs != null && lease instanceof PostgresCheckpointBlobStore.ReadLease postgresLease) {
			return postgresLease;
		}
		throw new IllegalArgumentException("Checkpoint requires an open read lease from the same blob store");
	}

}
