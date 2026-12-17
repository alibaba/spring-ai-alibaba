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
package com.alibaba.cloud.ai.graph.checkpoint.savers.jdbc;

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
import java.util.concurrent.ThreadLocalRandom;

record JdbcCheckpointStorage(JdbcManagedCheckpointSaver saver, JdbcCheckpointBlobStore blobs) implements CheckpointStorage {

	private static final String NEWEST_FIRST = " ORDER BY c.checkpoint_seq DESC";

	private static final int DEADLOCK_ATTEMPTS = 5;

	/**
	 * Runs one managed MySQL transaction, repeating it when InnoDB rolls it back as a deadlock victim.
	 * Concurrent savers can deadlock across threads: an update that changes the checkpoint id rewrites
	 * the primary key and takes gap locks on the unique checkpoint_seq index, and inserting a thread
	 * whose name was just released inserts next to the removed unique index entry. InnoDB expects the
	 * application to run a deadlocked transaction again. Oracle transactions are not repeated.
	 */
	private <T> T inTransaction(Transaction<T> transaction) throws Exception {
		for (int attempt = 1;; attempt++) {
			try {
				return transaction.run();
			}
			catch (Exception ex) {
				if (attempt >= DEADLOCK_ATTEMPTS || dialect() != JdbcCheckpointDialect.MYSQL || !isDeadlock(ex)) {
					throw ex;
				}
				try {
					Thread.sleep(ThreadLocalRandom.current().nextLong(5L, 25L) * attempt);
				}
				catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw ex;
				}
			}
		}
	}

	private static boolean isDeadlock(Throwable failure) {
		for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
			if (cause instanceof SQLException sql
					&& (sql.getErrorCode() == 1213 || "40001".equals(sql.getSQLState()))) {
				return true;
			}
			if (cause instanceof SQLException sql && sql.getNextException() != null
					&& sql.getNextException() != sql && isDeadlock(sql.getNextException())) {
				return true;
			}
		}
		return false;
	}

	@FunctionalInterface
	private interface Transaction<T> {

		T run() throws Exception;

	}

	private JdbcCheckpointDialect dialect() {
		return saver.dialect();
	}

	private String checkpoints() {
		return dialect().checkpointProjection()
				+ " FROM GRAPH_CHECKPOINT c JOIN GRAPH_THREAD t ON t.thread_id = c.thread_id";
	}

	private String active() {
		return " WHERE " + dialect().activeThread("t.");
	}

	private static final String NOT_RETAINED_BY_PARENT = """
			AND NOT EXISTS (SELECT 1 FROM GRAPH_CHECKPOINT_CHILD_REF link WHERE link.child_seq = c.checkpoint_seq)
			""";

	@Override
	public boolean supportsExternalCheckpoints() {
		return blobs != null;
	}

	@Override
	public boolean sharesTransactionWith(CheckpointStorage other) {
		return other instanceof JdbcCheckpointStorage jdbc && saver.sharesDataSource(jdbc.saver);
	}

	@Override
	public ReadLease openReadLease(boolean resume) {
		if (blobs == null) {
			throw new IllegalStateException("JDBC checkpoint read leases require a blob store");
		}
		return blobs.openRunLease(resume);
	}

	@Override
	public boolean ownsReadLease(ReadLease lease) {
		return blobs != null && blobs.ownsRunLease(lease);
	}

	private JdbcCheckpointBlobStore.ReadLease runLease(ReadLease lease) {
		if (lease == null) {
			return null;
		}
		if (!ownsReadLease(lease)) {
			throw new IllegalArgumentException("JDBC checkpoint requires an open read lease from the same blob store");
		}
		return (JdbcCheckpointBlobStore.ReadLease) lease;
	}

	@Override
	public Optional<Checkpoint> readCheckpoint(RunnableConfig config, ReadLease lease) {
		String id = config.checkPointId().orElse(null);
		String sql = checkpoints() + active() + (id == null ? NEWEST_FIRST + dialect().rows("1") : " AND c.checkpoint_id = ?");
		return read(sql, saver.checkpointThread(config), id, null, 0, runLease(lease)).checkpoints().stream().findFirst();
	}

	@Override
	public Optional<Checkpoint> readLatest(RunnableConfig config) {
		return read(checkpoints() + active() + NEWEST_FIRST + dialect().rows("1"), saver.checkpointThread(config), null, null, 0, null)
				.checkpoints().stream().findFirst();
	}

	@Override
	public Optional<Checkpoint> readForkSource(RunnableConfig config) {
		return config.checkPointId().map(id -> read(checkpoints() + " WHERE t.thread_name = ? AND c.checkpoint_id = ?",
				saver.checkpointThread(config), id, null, 0, null).checkpoints()).flatMap(rows -> rows.stream().findFirst());
	}

	@Override
	public Collection<Checkpoint> readHistory(RunnableConfig config) {
		return read(checkpoints() + active() + NEWEST_FIRST, saver.checkpointThread(config), null, null, 0, null).checkpoints();
	}

	@Override
	public HistoryPage readHistoryPage(RunnableConfig config, Long beforeSequence, int pageSize) {
		if (pageSize <= 0 || pageSize == Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Checkpoint history page size must be positive and below Integer.MAX_VALUE");
		}
		String sql = checkpoints() + active() + (beforeSequence == null ? "" : " AND c.checkpoint_seq < ?")
				+ NEWEST_FIRST + dialect().rows("?");
		return read(sql, saver.checkpointThread(config), null, beforeSequence, pageSize, null);
	}

	private HistoryPage read(String sql, String thread, String id, Long beforeSequence, int pageSize,
			JdbcCheckpointBlobStore.ReadLease runLease) {
		long started = System.nanoTime();
		boolean success = false;
		try (var connection = saver.openLeaseConnection(); var statement = connection.prepareStatement(sql)) {
			JdbcCheckpointDialect.begin(connection);
			// Keep body deletion out until the references selected below have received
			// durable pins. The query only returns checkpoint metadata and inline state.
			dialect().lockGuard(connection, false);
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
					var checkpoint = saver.readManagedCheckpoint(rows).withStorageMetadata(rows.getLong("checkpoint_revision"), null);
					checkpoints.add(checkpoint);
					refs.addAll(CheckpointBlobs.references(checkpoint));
					lastSequence = rows.getLong("checkpoint_seq");
				}
			}
			var lease = pin(connection, refs, runLease);
			connection.commit();
			checkpoints.forEach(checkpoint -> checkpoint.withStorageMetadata(checkpoint.storageRevision(), lease));
			success = true;
			return new HistoryPage(List.copyOf(checkpoints), cursor);
		}
		catch (Exception ex) {
			throw new IllegalStateException("Cannot read and pin JDBC checkpoint", ex);
		}
		finally {
			if (blobs != null) {
				blobs.observe("restore", started, success);
			}
		}
	}

	private JdbcCheckpointBlobStore.ReadLease pin(Connection connection, Set<Reference> refs,
			JdbcCheckpointBlobStore.ReadLease lease) throws SQLException {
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
			throw new IllegalStateException("External JDBC checkpoint values require the configured blob store");
		}
	}

	@Override
	public RunnableConfig commit(Write write, ReadLease lease) throws Exception {
		var runLease = runLease(lease);
		return saver.commitManaged(write, (thread, id) -> inTransaction(() -> {
			commitOnce(write, runLease, thread, id);
			return null;
		}));
	}

	private void commitOnce(Write write, JdbcCheckpointBlobStore.ReadLease runLease, String thread, String id)
			throws Exception {
		var retained = saver.checkpointsNumRetained(write.config());
		long started = System.nanoTime();
		int checkpointBytes = 0;
		JdbcCheckpointBlobStore.WriteStats committed = null;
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
				JdbcCheckpointDialect.rollback(connection, ex);
				throw ex;
			}
		}
		finally {
			if (blobs != null) {
				blobs.observeWrite(started, checkpointBytes, write.encodedBytes(), committed);
			}
		}
	}

	void writeDirect(String thread, String id, Checkpoint checkpoint) throws Exception {
		inTransaction(() -> {
			writeDirectOnce(thread, id, checkpoint);
			return null;
		});
	}

	private void writeDirectOnce(String thread, String id, Checkpoint checkpoint) throws Exception {
		try (var connection = saver.openLeaseConnection()) {
			saver.beginBoundWrite(connection, thread);
			try {
				var result = write(connection, thread, id, checkpoint, Map.of(), false);
				connection.commit();
				checkpoint.withStorageMetadata(result.revision(), null);
			}
			catch (Exception ex) {
				JdbcCheckpointDialect.rollback(connection, ex);
				throw ex;
			}
		}
	}

	private record Registered(long revision, Set<Reference> refs, int checkpointBytes, JdbcCheckpointBlobStore.WriteStats stats) {
	}

	private Registered write(Connection connection, String thread, String id, Checkpoint checkpoint,
			Map<String, byte[]> bodies, boolean requireRevision) throws Exception {
		var refs = CheckpointBlobs.references(checkpoint);
		requireBlobStore(refs);
		var stats = blobs == null ? null : blobs.ensureVersions(connection, refs, bodies);
		var state = saver.encodeManagedCheckpoint(checkpoint);
		long revision = id == null ? insert(connection, thread, checkpoint, state.json())
				: update(connection, thread, id, checkpoint, state.json(), requireRevision);
		long sequence = checkpointSequence(connection, checkpoint.getId());
		registerReferences(connection, sequence, refs);
		registerChildren(connection, sequence, GraphRunnerContext.retainedChildCheckpoints(checkpoint.runtimeData()));
		return new Registered(revision, refs, state.bytes(), stats);
	}

	private long insert(Connection connection, String thread, Checkpoint checkpoint, String state) throws SQLException {
		try (var upsert = connection.prepareStatement(dialect().upsertThread())) {
			upsert.setString(1, UUID.randomUUID().toString());
			upsert.setString(2, thread);
			upsert.executeUpdate();
		}
		try (var statement = connection.prepareStatement(dialect().insertCheckpoint())) {
			int next = bindCheckpoint(statement, checkpoint, state);
			statement.setString(next, thread);
			if (statement.executeUpdate() != 1) {
				throw new IllegalStateException("No active JDBC checkpoint thread: " + thread);
			}
		}
		return 0;
	}

	private long update(Connection connection, String thread, String id, Checkpoint checkpoint, String state,
			boolean requireRevision) throws SQLException {
		long expected = checkpoint.storageRevision();
		boolean revisionCheck = requireRevision || expected >= 0;
		String sql = dialect().updateCheckpoint() + (revisionCheck ? " AND c.checkpoint_revision = ?" : "");
		try (var statement = connection.prepareStatement(sql)) {
			int next = bindCheckpoint(statement, checkpoint, state);
			statement.setString(next++, thread);
			statement.setString(next++, id);
			if (revisionCheck) {
				statement.setLong(next, expected);
			}
			if (statement.executeUpdate() != 1) {
				if (revisionCheck) {
					throw new IllegalStateException("JDBC checkpoint was changed concurrently or has no revision: " + id);
				}
				throw new NoSuchElementException("JDBC checkpoint not found: " + id);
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

	private int bindCheckpoint(PreparedStatement statement, Checkpoint checkpoint, String state) throws SQLException {
		statement.setString(1, checkpoint.getId());
		statement.setString(2, checkpoint.getNodeId());
		statement.setString(3, checkpoint.getNextNodeId());
		return saver.bindManagedCheckpointState(statement, state);
	}

	private long checkpointSequence(Connection connection, String id) throws SQLException {
		try (var statement = connection.prepareStatement(
				"SELECT checkpoint_seq FROM GRAPH_CHECKPOINT WHERE checkpoint_id = ?" + dialect().lockReference())) {
			statement.setString(1, id);
			try (var rows = statement.executeQuery()) {
				if (!rows.next()) {
					throw new IllegalStateException("JDBC checkpoint is missing: " + id);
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

	private void registerChildren(Connection connection, long sequence, Set<String> children) throws SQLException {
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
				throw new IllegalArgumentException("JDBC checkpoint forks require the same DataSource for every saver");
			}
			if (!targets.add(saver.checkpointThread(entry.write().config()))) {
				throw new IllegalArgumentException("JDBC checkpoint forks require distinct destination threads");
			}
		}
		var observations = new ArrayList<ForkObservation>();
		boolean success = false;
		try (var connection = saver.openLeaseConnection()) {
			JdbcCheckpointDialect.begin(connection);
			dialect().lockGuard(connection, false);
			try {
				for (var entry : writes.stream().sorted(Comparator.comparing(e -> saver.checkpointThread(e.write().config())))
					.toList()) {
					var target = (JdbcCheckpointStorage) entry.storage();
					var config = entry.write().config();
					String thread = saver.checkpointThread(config);
					target.saver.fenceFork(connection, config, thread);
					if (entry.isolatedChild() && activeThread(connection, thread).isPresent()) {
						throw new IllegalStateException("JDBC checkpoint fork child thread already exists: " + thread);
					}
				}
				for (var entry : writes) {
					var write = entry.write();
					var target = (JdbcCheckpointStorage) entry.storage();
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
				JdbcCheckpointDialect.rollback(connection, ex);
				throw ex;
			}
		}
		finally {
			for (var observation : observations) {
				observation.blobs().observeWrite(observation.started(), observation.checkpointBytes(), observation.encodedBytes(),
						success ? observation.stats() : null);
			}
		}
		writes.forEach(entry -> ((JdbcCheckpointStorage) entry.storage()).saver
			.invalidateManagedCache(saver.checkpointThread(entry.write().config())));
	}

	private record ForkObservation(JdbcCheckpointBlobStore blobs, long started, int checkpointBytes, long encodedBytes,
			JdbcCheckpointBlobStore.WriteStats stats) {
	}

	private Optional<String> activeThread(Connection connection, String thread) throws SQLException {
		try (var statement = connection.prepareStatement("SELECT thread_id FROM GRAPH_THREAD WHERE " + dialect().activeThread(""))) {
			statement.setString(1, thread);
			try (var rows = statement.executeQuery()) {
				return rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
			}
		}
	}

	private void pruneHistory(Connection connection, String thread, int retained) throws SQLException {
		var stale = new ArrayList<String>();
		try (var statement = connection.prepareStatement("""
				SELECT c.checkpoint_id FROM GRAPH_CHECKPOINT c JOIN GRAPH_THREAD t ON t.thread_id = c.thread_id
				WHERE
				""" + dialect().activeThread("t.") + NEWEST_FIRST + dialect().skipRows())) {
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
		// Direct puts have already committed the checkpoint. Retry only the cleanup.
		inTransaction(() -> {
			try (var connection = saver.openLeaseConnection()) {
				saver.beginBoundWrite(connection, thread);
				try {
					deleteRetained(connection, thread, ids);
					connection.commit();
				}
				catch (Exception ex) {
					JdbcCheckpointDialect.rollback(connection, ex);
					throw ex;
				}
			}
			return null;
		});
	}

	private void deleteRetained(Connection connection, String thread, Collection<String> ids) throws SQLException {
		if (ids.isEmpty()) {
			return;
		}
		try (var statement = connection.prepareStatement(dialect().deleteCheckpoint() + NOT_RETAINED_BY_PARENT)) {
			for (String id : ids) {
				statement.setString(1, thread);
				statement.setString(2, id);
				statement.addBatch();
			}
			statement.executeBatch();
		}
	}

	LinkedList<Checkpoint> archive(String thread) throws Exception {
		return inTransaction(() -> archiveOnce(thread));
	}

	private LinkedList<Checkpoint> archiveOnce(String thread) throws Exception {
		try (var connection = saver.openLeaseConnection()) {
			saver.beginBoundWrite(connection, thread);
			String id = activeThread(connection, thread)
				.orElseThrow(() -> new IllegalStateException("No active JDBC checkpoint thread: " + thread));
			try (var archive = connection.prepareStatement("UPDATE GRAPH_THREAD SET is_released = TRUE, archived_at = "
					+ dialect().clock() + " WHERE thread_id = ?")) {
				archive.setString(1, id);
				archive.executeUpdate();
			}
			var checkpoints = new LinkedList<Checkpoint>();
			try (var statement = connection.prepareStatement(checkpoints() + " WHERE t.thread_id = ?" + NEWEST_FIRST)) {
				statement.setString(1, id);
				try (var rows = statement.executeQuery()) {
					while (rows.next()) {
						checkpoints.add(saver.readManagedCheckpoint(rows).withStorageMetadata(rows.getLong("checkpoint_revision"), null));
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
			JdbcCheckpointDialect.begin(connection);
			if (!dialect().lockGuard(connection, true)) {
				throw new IllegalStateException("Activate managed JDBC checkpoint writes before pruning archives");
			}
			var ids = new ArrayList<String>();
			try (var statement = connection.prepareStatement("""
					SELECT t.thread_id FROM GRAPH_THREAD t
					WHERE t.is_released = TRUE AND t.archived_at <= %s
					  AND NOT EXISTS (SELECT 1 FROM GRAPH_CHECKPOINT child
					      JOIN GRAPH_CHECKPOINT_CHILD_REF link ON link.child_seq = child.checkpoint_seq
					      WHERE child.thread_id = t.thread_id)
					ORDER BY t.archived_at, t.thread_id
					""".formatted(dialect().timeWithMillis(false)) + dialect().rows("?"))) {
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
