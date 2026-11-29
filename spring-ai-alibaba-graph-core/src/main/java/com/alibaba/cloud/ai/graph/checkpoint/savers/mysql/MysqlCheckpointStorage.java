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
package com.alibaba.cloud.ai.graph.checkpoint.savers.mysql;

import com.alibaba.cloud.ai.graph.GraphRunnerContext;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs.Reference;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

record MysqlCheckpointStorage(MysqlSaver saver, MysqlCheckpointBlobStore blobs) implements CheckpointStorage {

	private static final String CHECKPOINTS = """
			SELECT c.checkpoint_id, c.node_id, c.next_node_id,
			    JSON_UNQUOTE(JSON_EXTRACT(c.state_data, '$.binaryPayload')),
			    c.checkpoint_revision, c.checkpoint_seq
			FROM GRAPH_CHECKPOINT c JOIN GRAPH_THREAD t ON t.thread_id = c.thread_id
			""";

	private static final String ACTIVE = " WHERE t.active_thread_name = ?";

	private static final String NEWEST_FIRST = " ORDER BY c.checkpoint_seq DESC";

	private static final String NOT_RETAINED_BY_PARENT = """
			AND NOT EXISTS (SELECT 1 FROM GRAPH_CHECKPOINT_CHILD_REF link WHERE link.child_seq = c.checkpoint_seq)
			""";

	@Override
	public boolean supportsExternalCheckpoints() {
		return blobs != null;
	}

	@Override
	public boolean sharesTransactionWith(CheckpointStorage other) {
		return other instanceof MysqlCheckpointStorage mysql && saver.sharesDataSource(mysql.saver);
	}

	@Override
	public ReadLease openReadLease(boolean resume) {
		if (blobs == null) {
			throw new IllegalStateException("MySQL checkpoint read leases require a blob store");
		}
		return blobs.openRunLease(resume);
	}

	@Override
	public boolean ownsReadLease(ReadLease lease) {
		return blobs != null && blobs.ownsRunLease(lease);
	}

	private MysqlCheckpointBlobStore.ReadLease runLease(ReadLease lease) {
		if (lease == null) {
			return null;
		}
		if (!ownsReadLease(lease)) {
			throw new IllegalArgumentException("MySQL checkpoint requires an open read lease from the same blob store");
		}
		return (MysqlCheckpointBlobStore.ReadLease) lease;
	}

	@Override
	public Optional<Checkpoint> readCheckpoint(RunnableConfig config, ReadLease lease) {
		String id = config.checkPointId().orElse(null);
		String sql = CHECKPOINTS + ACTIVE + (id == null ? NEWEST_FIRST + " LIMIT 1" : " AND c.checkpoint_id = ?");
		return read(sql, saver.checkpointThread(config), id, null, 0, runLease(lease)).checkpoints().stream().findFirst();
	}

	@Override
	public Optional<Checkpoint> readLatest(RunnableConfig config) {
		return read(CHECKPOINTS + ACTIVE + NEWEST_FIRST + " LIMIT 1", saver.checkpointThread(config), null, null, 0, null)
				.checkpoints().stream().findFirst();
	}

	@Override
	public Optional<Checkpoint> readForkSource(RunnableConfig config) {
		return config.checkPointId().map(id -> read(CHECKPOINTS + " WHERE t.thread_name = ? AND c.checkpoint_id = ?",
				saver.checkpointThread(config), id, null, 0, null).checkpoints()).flatMap(rows -> rows.stream().findFirst());
	}

	@Override
	public Collection<Checkpoint> readHistory(RunnableConfig config) {
		return read(CHECKPOINTS + ACTIVE + NEWEST_FIRST, saver.checkpointThread(config), null, null, 0, null).checkpoints();
	}

	@Override
	public HistoryPage readHistoryPage(RunnableConfig config, Long beforeSequence, int pageSize) {
		if (pageSize <= 0 || pageSize == Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Checkpoint history page size must be positive and below Integer.MAX_VALUE");
		}
		String sql = CHECKPOINTS + ACTIVE + (beforeSequence == null ? "" : " AND c.checkpoint_seq < ?")
				+ NEWEST_FIRST + " LIMIT ?";
		return read(sql, saver.checkpointThread(config), null, beforeSequence, pageSize, null);
	}

	private HistoryPage read(String sql, String thread, String id, Long beforeSequence, int pageSize,
			MysqlCheckpointBlobStore.ReadLease runLease) {
		long started = System.nanoTime();
		boolean success = false;
		try (var connection = saver.openLeaseConnection(); var statement = connection.prepareStatement(sql)) {
			MysqlCheckpointSchema.begin(connection);
			// Keep body deletion out until the references selected below have received
			// durable pins. The query only returns checkpoint metadata and inline state.
			MysqlCheckpointSchema.lockGuard(connection, false);
			statement.setString(1, thread);
			int index = 2;
			if (id != null) {
				statement.setString(index++, id);
			}
			if (beforeSequence != null) {
				statement.setLong(index++, beforeSequence);
			}
			if (pageSize > 0) {
				statement.setInt(index, pageSize + 1);
			}
			var checkpoints = new ArrayList<Checkpoint>();
			Set<Reference> refs = new LinkedHashSet<>();
			Long cursor = null;
			try (var rows = statement.executeQuery()) {
				long lastSequence = 0;
				while (rows.next()) {
					if (pageSize > 0 && checkpoints.size() == pageSize) {
						cursor = lastSequence;
						break;
					}
					var checkpoint = saver.readCheckpoint(rows).withStorageMetadata(rows.getLong(5), null);
					checkpoints.add(checkpoint);
					refs.addAll(CheckpointBlobs.references(checkpoint));
					lastSequence = rows.getLong(6);
				}
			}
			var lease = pin(connection, refs, runLease);
			connection.commit();
			checkpoints.forEach(checkpoint -> checkpoint.withStorageMetadata(checkpoint.storageRevision(), lease));
			success = true;
			return new HistoryPage(List.copyOf(checkpoints), cursor);
		}
		catch (Exception ex) {
			throw new IllegalStateException("Cannot read and pin MySQL checkpoint", ex);
		}
		finally {
			if (blobs != null) {
				blobs.observe("restore", started, success);
			}
		}
	}

	private MysqlCheckpointBlobStore.ReadLease pin(Connection connection, Set<Reference> refs,
			MysqlCheckpointBlobStore.ReadLease lease) throws SQLException {
		if (refs.isEmpty()) {
			return lease;
		}
		requireBlobStore(refs);
		var pinned = lease == null ? blobs.viewLease(connection) : lease;
		pinned.pin(connection, refs);
		return pinned;
	}

	private void requireBlobStore(Set<Reference> refs) {
		if (blobs == null && !refs.isEmpty()) {
			throw new IllegalStateException("External MySQL checkpoint values require the configured blob store");
		}
	}

	@FunctionalInterface
	interface BoundWrite {

		void write(String thread, String checkpointId) throws Exception;

	}

	@Override
	public RunnableConfig commit(Write write, ReadLease lease) throws Exception {
		var runLease = runLease(lease);
		return saver.commitManaged(write, (thread, id) -> {
			var retained = saver.checkpointsNumRetained(write.config());
			long started = System.nanoTime();
			int checkpointBytes = 0;
			MysqlCheckpointBlobStore.WriteStats committed = null;
			try (var connection = saver.openLeaseConnection()) {
				saver.beginBoundWrite(connection, thread);
				try {
					var result = write(connection, thread, id, write.checkpoint(), write.bodies(), true);
					var reader = pin(connection, result.refs(), runLease);
					if (retained.isPresent()) {
						pruneHistory(connection, thread, retained.get());
					}
					connection.commit();
					checkpointBytes = result.checkpointBytes();
					committed = result.stats();
					write.checkpoint().withStorageMetadata(result.revision(), reader);
				}
				catch (Exception ex) {
					MysqlCheckpointSchema.rollback(connection, ex);
					throw ex;
				}
			}
			finally {
				if (blobs != null) {
					blobs.observeWrite(started, checkpointBytes, write.encodedBytes(), committed);
				}
			}
		});
	}

	void writeDirect(String thread, String id, Checkpoint checkpoint) throws Exception {
		try (var connection = saver.openLeaseConnection()) {
			saver.beginBoundWrite(connection, thread);
			try {
				var result = write(connection, thread, id, checkpoint, Map.of(), false);
				connection.commit();
				checkpoint.withStorageMetadata(result.revision(), null);
			}
			catch (Exception ex) {
				MysqlCheckpointSchema.rollback(connection, ex);
				throw ex;
			}
		}
	}

	private record Registered(long revision, Set<Reference> refs, int checkpointBytes, MysqlCheckpointBlobStore.WriteStats stats) {
	}

	private Registered write(Connection connection, String thread, String id, Checkpoint checkpoint,
			Map<String, byte[]> bodies, boolean requireRevision) throws Exception {
		var refs = CheckpointBlobs.references(checkpoint);
		requireBlobStore(refs);
		var stats = blobs == null ? null : blobs.ensureVersions(connection, refs, bodies);
		var state = saver.encodeState(checkpoint, true);
		long revision = id == null ? insert(connection, thread, checkpoint, state.json())
				: update(connection, thread, id, checkpoint, state.json(), requireRevision);
		long sequence = checkpointSequence(connection, checkpoint.getId());
		registerReferences(connection, sequence, refs);
		registerChildren(connection, sequence, GraphRunnerContext.retainedChildCheckpoints(checkpoint.runtimeData()));
		return new Registered(revision, refs, state.bytes(), stats);
	}

	private long insert(Connection connection, String thread, Checkpoint checkpoint, String state) throws SQLException {
		try (var upsert = connection.prepareStatement("""
				INSERT INTO GRAPH_THREAD(thread_id, thread_name, is_released) VALUES (?, ?, FALSE)
				ON DUPLICATE KEY UPDATE thread_id = thread_id
				""")) {
			upsert.setString(1, UUID.randomUUID().toString());
			upsert.setString(2, thread);
			upsert.executeUpdate();
		}
		try (var statement = connection.prepareStatement("""
				INSERT INTO GRAPH_CHECKPOINT(checkpoint_id, node_id, next_node_id, state_data, thread_id)
				SELECT ?, ?, ?, ?, thread_id FROM GRAPH_THREAD WHERE active_thread_name = ?
				""")) {
			bindCheckpoint(statement, thread, checkpoint, state);
			if (statement.executeUpdate() != 1) {
				throw new IllegalStateException("No active MySQL checkpoint thread: " + thread);
			}
		}
		return 0;
	}

	private long update(Connection connection, String thread, String id, Checkpoint checkpoint, String state,
			boolean requireRevision) throws SQLException {
		long expected = checkpoint.storageRevision();
		boolean revisionCheck = requireRevision || expected >= 0;
		var sql = """
				UPDATE GRAPH_CHECKPOINT c JOIN GRAPH_THREAD t ON t.thread_id = c.thread_id
				SET c.checkpoint_id = ?, c.node_id = ?, c.next_node_id = ?, c.state_data = ?
				WHERE t.active_thread_name = ? AND c.checkpoint_id = ?
				""" + (revisionCheck ? "AND c.checkpoint_revision = ?" : "");
		try (var statement = connection.prepareStatement(sql)) {
			bindCheckpoint(statement, thread, checkpoint, state);
			statement.setString(6, id);
			if (revisionCheck) {
				statement.setLong(7, expected);
			}
			if (statement.executeUpdate() != 1) {
				if (revisionCheck) {
					throw new IllegalStateException("MySQL checkpoint was changed concurrently or has no revision: " + id);
				}
				throw new NoSuchElementException("MySQL checkpoint not found: " + id);
			}
		}
		if (revisionCheck) {
			return expected + 1;
		}
		try (var statement = connection.prepareStatement(
				"SELECT checkpoint_revision FROM GRAPH_CHECKPOINT WHERE checkpoint_id = ?")) {
			statement.setString(1, checkpoint.getId());
			try (var rows = statement.executeQuery()) {
				rows.next();
				return rows.getLong(1);
			}
		}
	}

	private static void bindCheckpoint(PreparedStatement statement, String thread, Checkpoint checkpoint, String state)
			throws SQLException {
		statement.setString(1, checkpoint.getId());
		statement.setString(2, checkpoint.getNodeId());
		statement.setString(3, checkpoint.getNextNodeId());
		statement.setString(4, state);
		statement.setString(5, thread);
	}

	private static long checkpointSequence(Connection connection, String id) throws SQLException {
		try (var statement = connection.prepareStatement(
				"SELECT checkpoint_seq FROM GRAPH_CHECKPOINT WHERE checkpoint_id = ? FOR SHARE")) {
			statement.setString(1, id);
			try (var rows = statement.executeQuery()) {
				if (!rows.next()) {
					throw new IllegalStateException("MySQL checkpoint is missing: " + id);
				}
				return rows.getLong(1);
			}
		}
	}

	private static void registerReferences(Connection connection, long sequence, Set<Reference> refs) throws SQLException {
		try (var remove = connection.prepareStatement("DELETE FROM GRAPH_CHECKPOINT_BLOB_REF WHERE checkpoint_seq = ?");
				var insert = connection.prepareStatement("""
						INSERT INTO GRAPH_CHECKPOINT_BLOB_REF(checkpoint_seq, namespace, version) VALUES (?, ?, ?)
						""")) {
			remove.setLong(1, sequence);
			remove.executeUpdate();
			for (var ref : refs.stream().sorted().toList()) {
				insert.setLong(1, sequence);
				insert.setString(2, ref.namespace());
				insert.setString(3, ref.version());
				insert.addBatch();
			}
			insert.executeBatch();
		}
	}

	private static void registerChildren(Connection connection, long sequence, Set<String> children) throws SQLException {
		try (var remove = connection.prepareStatement("DELETE FROM GRAPH_CHECKPOINT_CHILD_REF WHERE parent_seq = ?");
				var insert = connection.prepareStatement("""
						INSERT INTO GRAPH_CHECKPOINT_CHILD_REF(parent_seq, child_seq) VALUES (?, ?)
						""")) {
			remove.setLong(1, sequence);
			remove.executeUpdate();
			for (String child : children.stream().sorted().toList()) {
				insert.setLong(1, sequence);
				insert.setLong(2, checkpointSequence(connection, child));
				insert.addBatch();
			}
			insert.executeBatch();
		}
	}

	@Override
	public void commitFork(List<ForkWrite> writes) throws Exception {
		var targets = new LinkedHashSet<String>();
		for (var entry : writes) {
			if (!sharesTransactionWith(entry.storage())) {
				throw new IllegalArgumentException("MySQL checkpoint forks require the same DataSource for every saver");
			}
			if (!targets.add(saver.checkpointThread(entry.write().config()))) {
				throw new IllegalArgumentException("MySQL checkpoint forks require distinct destination threads");
			}
		}
		var observations = new ArrayList<ForkObservation>();
		boolean success = false;
		try (var connection = saver.openLeaseConnection()) {
			MysqlCheckpointSchema.begin(connection);
			MysqlCheckpointSchema.lockGuard(connection, false);
			try {
				for (var entry : writes.stream().sorted(Comparator.comparing(e -> saver.checkpointThread(e.write().config())))
					.toList()) {
					var target = (MysqlCheckpointStorage) entry.storage();
					var config = entry.write().config();
					String thread = saver.checkpointThread(config);
					target.saver.fenceFork(connection, config, thread);
					if (entry.isolatedChild() && activeThread(connection, thread).isPresent()) {
						throw new IllegalStateException("MySQL checkpoint fork child thread already exists: " + thread);
					}
				}
				for (var entry : writes) {
					var write = entry.write();
					var target = (MysqlCheckpointStorage) entry.storage();
					String thread = saver.checkpointThread(write.config());
					long started = System.nanoTime();
					var result = target.write(connection, thread, null, write.checkpoint(), write.bodies(), true);
					if (target.blobs != null) {
						observations.add(new ForkObservation(target.blobs, started, result.checkpointBytes(), write.encodedBytes(), result.stats()));
					}
					if (!entry.isolatedChild()) {
						var retained = target.saver.checkpointsNumRetained(write.config());
						if (retained.isPresent()) {
							pruneHistory(connection, thread, retained.get());
						}
					}
				}
				connection.commit();
				success = true;
			}
			catch (Exception ex) {
				MysqlCheckpointSchema.rollback(connection, ex);
				throw ex;
			}
		}
		finally {
			for (var observation : observations) {
				observation.blobs().observeWrite(observation.started(), observation.checkpointBytes(), observation.encodedBytes(),
						success ? observation.stats() : null);
			}
		}
		writes.forEach(entry -> ((MysqlCheckpointStorage) entry.storage()).saver
			.invalidateManagedCache(saver.checkpointThread(entry.write().config())));
	}

	private record ForkObservation(MysqlCheckpointBlobStore blobs, long started, int checkpointBytes, long encodedBytes,
			MysqlCheckpointBlobStore.WriteStats stats) {
	}

	private static Optional<String> activeThread(Connection connection, String thread) throws SQLException {
		try (var statement = connection.prepareStatement("SELECT thread_id FROM GRAPH_THREAD WHERE active_thread_name = ?")) {
			statement.setString(1, thread);
			try (var rows = statement.executeQuery()) {
				return rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
			}
		}
	}

	private static void pruneHistory(Connection connection, String thread, int retained) throws SQLException {
		var stale = new ArrayList<String>();
		try (var statement = connection.prepareStatement("""
				SELECT c.checkpoint_id FROM GRAPH_CHECKPOINT c JOIN GRAPH_THREAD t ON t.thread_id = c.thread_id
				WHERE t.active_thread_name = ? ORDER BY c.checkpoint_seq DESC LIMIT 18446744073709551615 OFFSET ?
				""")) {
			statement.setString(1, thread);
			statement.setInt(2, retained);
			try (var rows = statement.executeQuery()) {
				while (rows.next()) {
					stale.add(rows.getString(1));
				}
			}
		}
		deleteRetained(connection, thread, stale);
	}

	void deleteRetained(String thread, Collection<String> ids) throws Exception {
		try (var connection = saver.openLeaseConnection()) {
			saver.beginBoundWrite(connection, thread);
			deleteRetained(connection, thread, ids);
			connection.commit();
		}
	}

	private static void deleteRetained(Connection connection, String thread, Collection<String> ids) throws SQLException {
		if (ids.isEmpty()) {
			return;
		}
		try (var statement = connection.prepareStatement("""
				DELETE c FROM GRAPH_CHECKPOINT c JOIN GRAPH_THREAD t ON t.thread_id = c.thread_id
				WHERE t.active_thread_name = ? AND c.checkpoint_id = ?
				""" + NOT_RETAINED_BY_PARENT)) {
			for (String id : ids) {
				statement.setString(1, thread);
				statement.setString(2, id);
				statement.addBatch();
			}
			statement.executeBatch();
		}
	}

	LinkedList<Checkpoint> archive(String thread) throws Exception {
		try (var connection = saver.openLeaseConnection()) {
			saver.beginBoundWrite(connection, thread);
			String id = activeThread(connection, thread)
				.orElseThrow(() -> new IllegalStateException("No active MySQL checkpoint thread: " + thread));
			try (var archive = connection.prepareStatement("""
					UPDATE GRAPH_THREAD SET is_released = TRUE, archived_at = UTC_TIMESTAMP(6) WHERE thread_id = ?
					""")) {
				archive.setString(1, id);
				archive.executeUpdate();
			}
			var checkpoints = new LinkedList<Checkpoint>();
			try (var statement = connection.prepareStatement(CHECKPOINTS + " WHERE t.thread_id = ?" + NEWEST_FIRST)) {
				statement.setString(1, id);
				try (var rows = statement.executeQuery()) {
					while (rows.next()) {
						checkpoints.add(saver.readCheckpoint(rows).withStorageMetadata(rows.getLong(5), null));
					}
				}
			}
			connection.commit();
			return checkpoints;
		}
	}

	@Override
	public int pruneArchivedThreads(Duration retention, int batchSize) throws SQLException {
		if (retention.toMillis() <= 0 || batchSize <= 0) {
			throw new IllegalArgumentException("Archive retention and batch size must be positive");
		}
		try (var connection = saver.openLeaseConnection()) {
			MysqlCheckpointSchema.begin(connection);
			if (!MysqlCheckpointSchema.lockGuard(connection, true)) {
				throw new IllegalStateException("Activate managed MySQL checkpoint writes before pruning archives");
			}
			var ids = new ArrayList<String>();
			try (var statement = connection.prepareStatement("""
					SELECT t.thread_id FROM GRAPH_THREAD t
					WHERE t.is_released AND t.archived_at <= TIMESTAMPADD(MICROSECOND, -? * 1000, UTC_TIMESTAMP(6))
					  AND NOT EXISTS (SELECT 1 FROM GRAPH_CHECKPOINT child
					      JOIN GRAPH_CHECKPOINT_CHILD_REF link ON link.child_seq = child.checkpoint_seq
					      WHERE child.thread_id = t.thread_id)
					ORDER BY t.archived_at, t.thread_id LIMIT ?
					""")) {
				statement.setLong(1, retention.toMillis());
				statement.setInt(2, batchSize);
				try (var rows = statement.executeQuery()) {
					while (rows.next()) {
						ids.add(rows.getString(1));
					}
				}
			}
			int removed = 0;
			try (var statement = connection.prepareStatement("DELETE FROM GRAPH_THREAD WHERE thread_id = ?")) {
				for (String id : ids) {
					statement.setString(1, id);
					removed += statement.executeUpdate();
				}
			}
			connection.commit();
			return removed;
		}
	}

	@Override
	public Optional<GarbageCollector> garbageCollector() {
		return Optional.ofNullable(blobs);
	}

}
