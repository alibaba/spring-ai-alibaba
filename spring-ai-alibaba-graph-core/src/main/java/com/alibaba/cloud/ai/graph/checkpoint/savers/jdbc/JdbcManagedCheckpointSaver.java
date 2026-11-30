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

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.ManagedCheckpointSaver;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedList;

import javax.sql.DataSource;

/** Shared transactional saver operations for JDBC backends that opt in. */
public abstract class JdbcManagedCheckpointSaver extends AbstractJdbcCheckpointSaver implements ManagedCheckpointSaver {

	protected final DataSource dataSource;

	private final JdbcCheckpointDialect dialect;
	private boolean managedCheckpoints;

	protected JdbcManagedCheckpointSaver(DataSource dataSource, int maxCachedThreads, boolean managedCheckpoints,
			JdbcCheckpointDialect dialect) {
		super(maxCachedThreads);
		this.dataSource = dataSource;
		this.dialect = dialect;
		this.managedCheckpoints = managedCheckpoints;
	}

	@Override
	public final boolean managedCheckpointsEnabled() {
		return managedCheckpoints;
	}

	/** Resolves the mode for this saver after its schema has been prepared. */
	protected final void initializeCheckpointMode(Connection connection, boolean fresh, Boolean requested)
			throws SQLException {
		boolean activated = false;
		if (checkpointTableExists(connection, "GRAPH_CHECKPOINT_GUARD")) {
			try (var statement = connection.createStatement();
					var rows = statement.executeQuery("SELECT managed_only FROM GRAPH_CHECKPOINT_GUARD WHERE singleton = 1")) {
				if (!rows.next()) {
					throw new SQLException("Managed JDBC checkpoint marker was not initialized");
				}
				activated = rows.getBoolean(1);
			}
		}
		if (!activated && fresh && !Boolean.FALSE.equals(requested)) {
			activateManagedCheckpointWrites(connection);
			activated = true;
		}
		managedCheckpoints = activated;
	}

	protected final boolean checkpointTableExists(Connection connection, String table) throws SQLException {
		String query = dialect == JdbcCheckpointDialect.MYSQL
				? "SELECT 1 FROM information_schema.tables WHERE table_schema = DATABASE() AND UPPER(table_name) = ?"
				: "SELECT 1 FROM user_tables WHERE table_name = ?";
		try (var statement = connection.prepareStatement(query)) {
			statement.setString(1, table);
			try (var rows = statement.executeQuery()) {
				return rows.next();
			}
		}
	}

	@Override
	public final CheckpointStorage checkpointStorage(CheckpointBlobStore blobStore) {
		requireManagedCheckpoints();
		if (blobStore == null) {
			return managedStorage();
		}
		if (!(blobStore instanceof JdbcCheckpointBlobStore jdbc) || jdbc.dialect() != dialect
				|| !jdbc.usesDataSource(dataSource)) {
			throw new IllegalArgumentException("Managed checkpoint bodies require a compatible JDBC blob store on the same DataSource");
		}
		return new JdbcCheckpointStorage(this, jdbc);
	}

	/** Completes the one-way cutover after earlier executions and archivers drain. */
	public final void activateManagedCheckpointWrites() throws SQLException {
		try (var connection = openLeaseConnection()) {
			activateManagedCheckpointWrites(connection);
		}
	}

	private void activateManagedCheckpointWrites(Connection connection) throws SQLException {
		try (var statement = connection.createStatement()) {
			JdbcCheckpointDialect.begin(connection);
			dialect.lockGuard(connection, true);
			statement.executeUpdate("UPDATE GRAPH_CHECKPOINT_GUARD SET managed_only = TRUE WHERE singleton = 1");
			connection.commit();
		}
		catch (SQLException ex) {
			JdbcCheckpointDialect.rollback(connection, ex);
			throw ex;
		}
	}

	/** Removes one bounded batch of old archives with no retained parent references. */
	public final int pruneArchivedThreads(Duration retention, int batchSize) throws SQLException {
		requireManagedCheckpoints();
		return managedStorage().pruneArchivedThreads(retention, batchSize);
	}

	private JdbcCheckpointStorage managedStorage() {
		return new JdbcCheckpointStorage(this, null);
	}

	private void requireManagedCheckpoints() {
		if (!managedCheckpoints) {
			throw new IllegalStateException("Activate managed checkpoints in storage, then recreate the saver");
		}
	}

	protected final void writeManagedCheckpoint(String thread, String id, Checkpoint checkpoint) throws Exception {
		managedStorage().writeDirect(thread, id, checkpoint);
	}

	protected final void pruneManagedCheckpoints(String thread, Collection<String> ids) throws Exception {
		managedStorage().deleteRetained(thread, ids);
	}

	protected final LinkedList<Checkpoint> archiveManagedCheckpoints(String thread) throws Exception {
		return managedStorage().archive(thread);
	}

	JdbcCheckpointDialect dialect() {
		return dialect;
	}

	boolean sharesDataSource(JdbcManagedCheckpointSaver other) {
		return dialect == other.dialect && dataSource == other.dataSource;
	}

	String checkpointThread(RunnableConfig config) {
		return threadId(config);
	}

	RunnableConfig commitManaged(CheckpointStorage.Write write, JdbcCheckpointMutation mutation) throws Exception {
		return putUsing(write.config(), write.checkpoint(), mutation, false);
	}

	void invalidateManagedCache(String thread) {
		invalidateLatestCheckpoint(thread);
	}

	void beginBoundWrite(Connection connection, String thread) throws SQLException {
		JdbcCheckpointDialect.begin(connection);
		dialect.lockGuard(connection, false);
		lockExecutionThread(connection, thread);
		beginCheckpointWrite(connection);
		if (!hasBoundWriteLease()) {
			requireNoActiveExecution(connection, thread);
		}
	}

	void fenceFork(Connection connection, RunnableConfig config, String thread) throws SQLException {
		lockExecutionThread(connection, thread);
		if (!fenceExecutionLease(connection, config, thread)) {
			requireNoActiveExecution(connection, thread);
		}
	}

	private void requireNoActiveExecution(Connection connection, String thread) throws SQLException {
		try (var statement = connection.prepareStatement("""
				SELECT 1 FROM graph_execution_lease WHERE thread_name = ? AND expires_at >
				""" + dialect.executionClock())) {
			statement.setString(1, thread);
			try (var rows = statement.executeQuery()) {
				if (rows.next()) {
					throw new IllegalStateException("A durable graph execution is already active for thread '" + thread + "'");
				}
			}
		}
	}

	@Override
	protected final void lockExecutionThread(Connection connection, String thread) throws SQLException {
		if (managedCheckpoints) {
			dialect.lockExecutionThread(connection, thread);
		}
	}

	@Override
	protected final Connection openLeaseConnection() throws SQLException {
		return dataSource.getConnection();
	}

	/** Holds the shared cutover guard until the compatibility mutation commits. */
	protected final void requireCompatibilityWrite(Connection connection) throws SQLException {
		if (checkpointTableExists(connection, "GRAPH_CHECKPOINT_GUARD") && dialect.lockGuard(connection, false)) {
			throw new IllegalStateException("Checkpoint storage is now managed. Recreate the saver after cutover.");
		}
	}

	protected int bindManagedCheckpointState(PreparedStatement statement, String json) throws SQLException {
		statement.setString(4, json);
		return 5;
	}

	protected abstract StateSerializer checkpointSerializer();

	protected abstract Checkpoint readManagedCheckpoint(ResultSet resultSet)
			throws SQLException, IOException, ClassNotFoundException;

	record EncodedCheckpoint(String json, int bytes) {
	}

	EncodedCheckpoint encodeManagedCheckpoint(Checkpoint checkpoint) throws IOException {
		var bytes = checkpoint.stateBytesForStorage(checkpointSerializer());
		var encoded = Base64.getEncoder().encodeToString(bytes);
		return new EncodedCheckpoint("{\"binaryPayload\": \"" + encoded + "\", \"managedCheckpoint\": true}", bytes.length);
	}

}
