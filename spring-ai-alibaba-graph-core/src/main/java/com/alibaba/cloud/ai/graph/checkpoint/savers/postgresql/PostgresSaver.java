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
package com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.GraphRunnerContext;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs.Reference;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.ManagedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresCheckpointBlobStore.ReadLease;
import com.alibaba.cloud.ai.graph.checkpoint.savers.jdbc.AbstractJdbcCheckpointSaver;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

import org.postgresql.ds.PGSimpleDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;

/**
 * <p>
 * PostgresSaver stores Graph state in a PostgreSQL database and keeps only a bounded
 * latest-checkpoint cache in memory.
 * </p>
 * <p>
 * Two tables are used to store the workflow state:
 *
 * <pre>
 *     CREATE TABLE GraphThread (
 *          thread_id UUID PRIMARY KEY,
 *          thread_name VARCHAR(255),
 *          is_released BOOLEAN DEFAULT FALSE NOT NULL
 *     )
 *     CREATE UNIQUE INDEX idx_unique_lg4jthread_thread_name_unreleased
 *          ON GraphThread(thread_name) WHERE is_released = FALSE
 *
 *     CREATE TABLE GraphCheckpoint (
 *          checkpoint_seq BIGSERIAL UNIQUE,
 *          checkpoint_id UUID PRIMARY KEY,
 *          parent_checkpoint_id UUID,
 *          thread_id UUID NOT NULL,
 *          node_id VARCHAR(255),
 *          next_node_id VARCHAR(255),
 *          state_data JSONB NOT NULL,
 *          state_content_type VARCHAR(100) NOT NULL,
 *          saved_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
 *
 *          CONSTRAINT fk_thread
 *              FOREIGN KEY(thread_id)
 *              REFERENCES GraphThread(thread_id)
 *              ON DELETE CASCADE
 *     )
 * </pre>
 * </p>
 * <p>
 * A builder can be used to create an instance of PostgresSaver. The builder
 * allows to configure the following options:
 * - DataSource: indicates which data source should be used to connect
 * to the database
 * - CreateOption : indicates whether the tables should be created or
 * existing tables should be used.
 * - MaxCachedThreads: indicates how many latest checkpoints are kept in memory.
 * </p>
 * <p>
 * Ex:
 *
 * <pre>
 * var saver = PostgresSaver.builder()
 *         .stateSerializer(STATE_SERIALIZER)
 *         .createOption(CreateOption.CREATE_OR_REPLACE)
 *         .datasource(DATA_SOURCE)
 *         .build();
 * </pre>
 * </p>
 */
public class PostgresSaver extends AbstractJdbcCheckpointSaver implements ManagedCheckpointSaver {

	private static final Logger log = LoggerFactory.getLogger(PostgresSaver.class);

	// DDL statements
	private static final String DROP_TABLES = """
			DROP TABLE IF EXISTS graph_checkpoint_blob_ref;
			DROP TABLE IF EXISTS graph_checkpoint_child_ref;
			DROP TABLE IF EXISTS GraphCheckpoint CASCADE;
			DROP TABLE IF EXISTS GraphThread CASCADE;
			DROP TABLE IF EXISTS graph_checkpoint_write_format;
			""";

	private static final String CREATE_TABLES = """
			CREATE TABLE IF NOT EXISTS GraphThread (
			     thread_id UUID PRIMARY KEY,
			     thread_name VARCHAR(255),
			     is_released BOOLEAN DEFAULT FALSE NOT NULL
			 );

			 CREATE TABLE IF NOT EXISTS GraphCheckpoint (
			     checkpoint_seq BIGSERIAL UNIQUE,
			     checkpoint_id UUID PRIMARY KEY,
			     parent_checkpoint_id UUID,
			     thread_id UUID NOT NULL,
			     node_id VARCHAR(255),
			     next_node_id VARCHAR(255),
			     state_data JSONB NOT NULL,
			     state_content_type VARCHAR(100) NOT NULL,
			     saved_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,

			     CONSTRAINT fk_thread
			         FOREIGN KEY(thread_id)
			         REFERENCES GraphThread(thread_id)
			         ON DELETE CASCADE
			 );
			""";

	private static final String CREATE_INDEXES = """
			CREATE INDEX IF NOT EXISTS idx_lg4jcheckpoint_thread_id ON GraphCheckpoint(thread_id);
			CREATE INDEX IF NOT EXISTS idx_lg4jcheckpoint_thread_id_sequence ON GraphCheckpoint(thread_id, checkpoint_seq DESC);
			""";

	private static final String CREATE_ACTIVE_THREAD_INDEX = """
			CREATE UNIQUE INDEX IF NOT EXISTS idx_unique_lg4jthread_thread_name_unreleased
			    ON GraphThread(thread_name) WHERE is_released = FALSE
			""";

	private static final String ADD_CHECKPOINT_SEQUENCE_COLUMN = """
			ALTER TABLE GraphCheckpoint ADD COLUMN checkpoint_seq bigint;
			CREATE SEQUENCE graphcheckpoint_checkpoint_seq_seq AS bigint OWNED BY GraphCheckpoint.checkpoint_seq;
			WITH ordered AS (
			    SELECT checkpoint_id, row_number() OVER (ORDER BY saved_at ASC NULLS LAST, checkpoint_id) AS seq
			    FROM GraphCheckpoint
			)
			UPDATE GraphCheckpoint c SET checkpoint_seq = ordered.seq FROM ordered
			WHERE c.checkpoint_id = ordered.checkpoint_id;
			SELECT setval('graphcheckpoint_checkpoint_seq_seq', coalesce(max(checkpoint_seq), 1),
			    max(checkpoint_seq) IS NOT NULL) FROM GraphCheckpoint;
			ALTER TABLE GraphCheckpoint ALTER COLUMN checkpoint_seq SET NOT NULL,
			    ALTER COLUMN checkpoint_seq SET DEFAULT nextval('graphcheckpoint_checkpoint_seq_seq'::regclass),
			    ADD UNIQUE (checkpoint_seq);
			""";

	private static final String HAS_CHECKPOINT_SEQUENCE_COLUMN = """
			SELECT 1
			FROM pg_attribute
			WHERE attrelid = 'graphcheckpoint'::regclass AND attname = 'checkpoint_seq' AND NOT attisdropped
			""";

	// DML statements
	private static final String UPSERT_THREAD = """
			INSERT INTO GraphThread (thread_id, thread_name, is_released)
			VALUES (?, ?, FALSE)
			ON CONFLICT (thread_name) WHERE is_released = FALSE DO NOTHING
			""";

	private Optional<UUID> lockActiveThread(Connection connection, String threadId) throws SQLException {
		try (var statement = connection.prepareStatement("""
				SELECT thread_id FROM GraphThread WHERE thread_name = ? AND NOT is_released FOR SHARE
				""")) {
			statement.setString(1, threadId);
			try (var rows = statement.executeQuery()) {
				return rows.next() ? Optional.of(rows.getObject(1, UUID.class)) : Optional.empty();
			}
		}
	}

	private static final String INSERT_CHECKPOINT = """
			INSERT INTO GraphCheckpoint(
			checkpoint_id,
			parent_checkpoint_id,
			thread_id,
			node_id,
			next_node_id,
			state_data,
			state_content_type)
			VALUES (?, ?, ?, ?, ?, ?::jsonb, ?)
			""";

	private static final String UPDATE_CHECKPOINT = """
			UPDATE GraphCheckpoint c
			SET
			  checkpoint_id = ?,
			  node_id = ?,
			  next_node_id = ?,
			  state_data = ?::jsonb,
			  state_content_type = ?
			FROM GraphThread t
			WHERE c.thread_id = t.thread_id
			  AND t.thread_name = ? AND t.is_released = FALSE
			  AND c.checkpoint_id = ?
			""";

	private static final String CHECKPOINT_COLUMNS = """
			c.checkpoint_id, c.node_id, c.next_node_id,
			c.state_data->>'binaryPayload' AS base64_data,
			c.state_data ?? 'blobReferences' AS versioned_format,
			c.state_content_type
			""";

	private static final String SELECT_CHECKPOINTS = """
			SELECT %s
			FROM GraphCheckpoint c
			  JOIN GraphThread t ON c.thread_id = t.thread_id
			WHERE t.thread_name = ? AND t.is_released = FALSE
			ORDER BY c.checkpoint_seq DESC
			""".formatted(CHECKPOINT_COLUMNS);

	private static final String SELECT_LATEST_CHECKPOINT = SELECT_CHECKPOINTS + " LIMIT 1";

	private static final String SELECT_CHECKPOINT_PAGE = SELECT_CHECKPOINTS + " LIMIT ?";

	private static final String SELECT_CHECKPOINT_PAGE_BEFORE = SELECT_CHECKPOINT_PAGE.replace(
			"ORDER BY c.checkpoint_seq DESC", "AND c.checkpoint_seq < ? ORDER BY c.checkpoint_seq DESC");

	private static final String SELECT_CHECKPOINT_BY_ID = """
			SELECT %s
			FROM GraphCheckpoint c
			  JOIN GraphThread t ON c.thread_id = t.thread_id
			WHERE t.thread_name = ? AND t.is_released = FALSE
			  AND c.checkpoint_id = ?
			""".formatted(CHECKPOINT_COLUMNS);

	private static final String SELECT_FORK_SOURCE = SELECT_CHECKPOINT_BY_ID.replace(" AND t.is_released = FALSE", "");

	private static final String RELEASE_THREAD = """
			UPDATE GraphThread
			SET is_released = TRUE
			WHERE thread_id = ? AND is_released = FALSE
			""";

	private static final String SELECT_RELEASED_CHECKPOINTS = """
			SELECT %s FROM GraphCheckpoint c WHERE c.thread_id = ? ORDER BY c.checkpoint_seq DESC
			""".formatted(CHECKPOINT_COLUMNS);

	private static final String DELETE_CHECKPOINTS = """
			DELETE FROM GraphCheckpoint c
			USING GraphThread t
			WHERE c.thread_id = t.thread_id
			  AND t.thread_name = ? AND t.is_released = FALSE
			  AND c.checkpoint_id IN (%s)
			  AND NOT EXISTS (SELECT 1 FROM graph_checkpoint_child_ref r WHERE r.child_checkpoint_id = c.checkpoint_id)
			""";

	/**
	 * Datasource used to create the store
	 */
	protected final DataSource datasource;

	private final StateSerializer stateSerializer;

	private final CreateOption createOption;

	private final ObjectMapper manifestSerializer = new ObjectMapper();

	/**
	 * Private constructor used by the builder to create a new instance of
	 * PostgresSaver.
	 *
	 * @param builder the builder
	 */
	private PostgresSaver(Builder builder) throws SQLException {
		super(builder.maxCachedThreads);
		this.datasource = builder.datasource;
		this.stateSerializer = builder.stateSerializer;
		this.createOption = builder.createOption;
		initTable(createOption);
	}

	/**
	 * Creates an instance of a builder that allows to configure and create a new
	 * instance of PostgresSaver.
	 *
	 * @return a new instance of the builder.
	 */
	public static Builder builder() {
		return new Builder();
	}

	private void rollback(Connection conn, Checkpoint checkpoint, String threadId) {
		if (conn == null) {
			return;
		}

		requireNonNull(checkpoint, "checkpoint cannot be null");

		try {
			conn.rollback();
			log.warn("Transaction rolled back for checkpoint {}", checkpoint.getId());
		}
		catch (SQLException exRollback) {
			log.error("Failed to rollback transaction for checkpoint id {} in thread {}",
					checkpoint.getId(),
					threadId,
					exRollback);
		}
	}

	private void rollback(Connection conn, String threadId) {
		if (conn == null) {
			return;
		}

		try {
			conn.rollback();
			log.warn("Transaction rolled back for thread {}", threadId);
		}
		catch (SQLException exRollback) {
			log.error("Failed to rollback transaction for thread {}", threadId, exRollback);
		}
	}

	private record EncodedCheckpoint(String json, int stateBytes, Set<Reference> references) {
	}

	private EncodedCheckpoint encodeState(Connection connection, Checkpoint checkpoint) throws SQLException, IOException {
		// Take the lock before reading the mode so a cutover drains in-flight writers.
		try (var statement = connection.createStatement()) {
			statement.execute("LOCK TABLE GraphCheckpoint IN ROW EXCLUSIVE MODE");
		}
		if (legacyWrites(connection)) {
			if (checkpoint.hasExternalFormat() || !GraphRunnerContext.canWriteBareCheckpoint(checkpoint.runtimeData())) {
				throw new IllegalStateException("This checkpoint requires checkpoint-v1. Complete the format cutover first.");
			}
			var binaryData = stateSerializer.dataToBytes(checkpoint.getState());
			return new EncodedCheckpoint(format("{\"binaryPayload\": \"%s\"}",
					Base64.getEncoder().encodeToString(binaryData)), binaryData.length, Set.of());
		}
		var binaryData = stateSerializer.dataToBytes(checkpoint.stateForStorage());
		var base64Data = Base64.getEncoder().encodeToString(binaryData);
		var references = CheckpointBlobs.references(checkpoint);
		var manifest = manifestSerializer.writeValueAsString(references.stream().sorted().toList());
		var childCheckpoints = manifestSerializer.writeValueAsString(
				GraphRunnerContext.retainedChildCheckpoints(checkpoint.runtimeData()).stream().sorted().toList());
		return new EncodedCheckpoint(format("""
				{"binaryPayload": "%s", "blobReferences": %s, "childCheckpoints": %s}
				""", base64Data, manifest, childCheckpoints), binaryData.length, references);
	}

	private boolean legacyWrites(Connection connection) throws SQLException {
		try (var statement = connection.createStatement()) {
			// CREATE_NONE can target a schema provisioned by the published saver.
			if (createOption == CreateOption.CREATE_NONE) {
				try (var rows = statement.executeQuery("SELECT " + PostgresCheckpointBlobStore.WRITE_FORMAT_INSTALLED)) {
					rows.next();
					if (!rows.getBoolean(1)) {
						return false;
					}
				}
			}
			try (var rows = statement.executeQuery("SELECT legacy IS TRUE FROM graph_checkpoint_write_format WHERE singleton")) {
				if (!rows.next()) {
					throw new SQLException("Missing PostgreSQL checkpoint write mode");
				}
				return rows.getBoolean(1);
			}
		}
	}

	/**
	 * Prepare an existing schema for a rolling upgrade before starting any upgraded
	 * writers. This is only available before a versioned checkpoint has been written
	 * and while physical blob deletion is disabled.
	 */
	public void prepareLegacyCheckpointWrites() throws SQLException {
		changeCheckpointWriteMode(true);
	}

	/**
	 * Switches all upgraded instances in this schema to checkpoint-v1 and fences
	 * legacy writers. Drain old readers before calling. The cutover is one-way.
	 */
	public void activateCheckpointV1Writes() throws SQLException {
		changeCheckpointWriteMode(false);
	}

	private void changeCheckpointWriteMode(boolean legacy) throws SQLException {
		try (var connection = getConnection(); var statement = connection.createStatement()) {
			connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
			connection.setAutoCommit(false);
			statement.execute("LOCK TABLE GraphCheckpoint IN SHARE ROW EXCLUSIVE MODE");
			try (var rows = statement.executeQuery("SELECT " + PostgresCheckpointBlobStore.WRITE_FORMAT_INSTALLED)) {
				rows.next();
				if (!rows.getBoolean(1)) {
					throw new IllegalStateException("Initialize the PostgreSQL checkpoint schema before changing write mode");
				}
			}
			if (legacy) {
				try (var rows = statement.executeQuery("""
						SELECT EXISTS (SELECT 1 FROM graph_checkpoint_write_format WHERE NOT legacy)
						    OR EXISTS (SELECT 1 FROM GraphCheckpoint WHERE state_data ? 'blobReferences')
						    OR EXISTS (SELECT 1 FROM graph_checkpoint_blob_gc_enabled)
						""")) {
					rows.next();
					if (rows.getBoolean(1)) {
						throw new IllegalStateException("Cannot enter legacy mode after checkpoint-v1 writes or while blob deletion is enabled");
					}
				}
			}
			if (statement.executeUpdate("UPDATE graph_checkpoint_write_format SET legacy = " + legacy + " WHERE singleton") != 1) {
				throw new SQLException("Missing PostgreSQL checkpoint write mode");
			}
			connection.commit();
		}
	}

	private Map<String, Object> decodeState(byte[] binaryPayload, String contentType) throws IOException, ClassNotFoundException {
		if (!Objects.equals(contentType, stateSerializer.contentType())) {
			throw new IllegalStateException(
					format("Content Type used for store state '%s' is different from one '%s' used for deserialize it",
							contentType,
							stateSerializer.contentType()));
		}

		byte[] bytes = Base64.getDecoder().decode(binaryPayload);
		return stateSerializer.dataFromBytes(bytes);
	}

	protected void initTable(CreateOption createOption) throws SQLException {
		String sqlCommand = null;
		try (Connection connection = getConnection(); Statement statement = connection.createStatement()) {
			if (createOption == CreateOption.CREATE_OR_REPLACE) {
				log.trace("Executing drop tables:\n---\n{}---", DROP_TABLES);
				sqlCommand = DROP_TABLES;
				statement.executeUpdate(sqlCommand);
				statement.executeUpdate(DROP_EXECUTION_LEASE);
			}
			if (createOption == CreateOption.CREATE_OR_REPLACE ||
				createOption == CreateOption.CREATE_IF_NOT_EXISTS) {
				log.trace("Executing create tables:\n---\n{}---", CREATE_TABLES);
				sqlCommand = CREATE_TABLES;
				statement.executeUpdate(sqlCommand);
				statement.executeUpdate(CREATE_EXECUTION_LEASE.formatted("TIMESTAMP WITH TIME ZONE"));
				if (!connection.getAutoCommit()) {
					connection.commit();
				}
				connection.setAutoCommit(false);

				log.trace("Ensuring checkpoint sequence column exists");
				sqlCommand = ADD_CHECKPOINT_SEQUENCE_COLUMN;
				ensureCheckpointSequenceColumn(connection);

				log.trace("Executing create indexes:\n---\n{}---", CREATE_INDEXES);
				sqlCommand = CREATE_INDEXES;
				statement.executeUpdate(sqlCommand);
				connection.commit();
				sqlCommand = CREATE_ACTIVE_THREAD_INDEX;
				statement.executeUpdate(sqlCommand);
				connection.commit();
				PostgresCheckpointBlobStore.initializeSchema(connection);
				connection.commit();
			}
		}
		catch (SQLException ex) {
			log.error("error executing command\n{}\n", sqlCommand, ex);
			throw ex;
		}
	}

	private void ensureCheckpointSequenceColumn(Connection connection) throws SQLException {
		if (hasCheckpointSequenceColumn(connection)) {
			return;
		}
		try (var statement = connection.createStatement()) {
			statement.execute("LOCK TABLE GraphCheckpoint IN ACCESS EXCLUSIVE MODE");
			if (!hasCheckpointSequenceColumn(connection)) {
				statement.execute(ADD_CHECKPOINT_SEQUENCE_COLUMN);
			}
		}
	}

	private boolean hasCheckpointSequenceColumn(Connection connection) throws SQLException {
		try (Statement statement = connection.createStatement();
				ResultSet resultSet = statement.executeQuery(HAS_CHECKPOINT_SEQUENCE_COLUMN)) {
			return resultSet.next();
		}
	}

	private Checkpoint readCheckpoint(ResultSet resultSet)
			throws SQLException, IOException, ClassNotFoundException {
		var checkpoint = Checkpoint.builder()
			.id(resultSet.getString("checkpoint_id"))
			.nodeId(resultSet.getString("node_id"))
			.nextNodeId(resultSet.getString("next_node_id"));
		var state = decodeState(resultSet.getBytes("base64_data"), resultSet.getString("state_content_type"));
		return (resultSet.getBoolean("versioned_format")
				? checkpoint.stateFromVersionedStorage(state) : checkpoint.state(state)).build();
	}

	public void validateBlobStore(PostgresCheckpointBlobStore blobs) {
		blobs.requireDataSource(datasource);
	}

	@Override
	public CheckpointStorage checkpointStorage(CheckpointBlobStore blobStore) {
		if (blobStore == null) {
			return new PostgresCheckpointStorage(this, null);
		}
		if (!(blobStore instanceof PostgresCheckpointBlobStore postgresBlobs)) {
			throw new IllegalArgumentException("PostgreSQL checkpoint offloading requires a paired PostgreSQL saver and blob store");
		}
		validateBlobStore(postgresBlobs);
		return new PostgresCheckpointStorage(this, postgresBlobs);
	}

	public boolean sharesDataSource(PostgresSaver other) {
		return datasource == other.datasource;
	}

	public Optional<Checkpoint> getPinned(RunnableConfig config, PostgresCheckpointBlobStore blobs, ReadLease lease) {
		String id = config.checkPointId().orElse(null);
		String sql = id == null ? SELECT_LATEST_CHECKPOINT : SELECT_CHECKPOINT_BY_ID;
		return readHistory(sql, config, id, blobs, lease, null, 0).checkpoints().stream().findFirst();
	}

	/** Reads the exact retained child even if its thread has since been archived. */
	public Optional<Checkpoint> getForkSource(RunnableConfig config, PostgresCheckpointBlobStore blobs) {
		var id = config.checkPointId().orElseThrow();
		return readHistory(SELECT_FORK_SOURCE, config, id, blobs, null, null, 0).checkpoints().stream().findFirst();
	}

	public Collection<Checkpoint> listPinned(RunnableConfig config, PostgresCheckpointBlobStore blobs) {
		return readHistory(SELECT_CHECKPOINTS, config, null, blobs, null, null, 0).checkpoints();
	}

	/** Reads the current head from PostgreSQL, bypassing the optional local cache. */
	public Optional<Checkpoint> getLatest(RunnableConfig config, PostgresCheckpointBlobStore blobs) {
		return readHistory(SELECT_LATEST_CHECKPOINT, config, null, blobs, null, null, 0).checkpoints().stream().findFirst();
	}

	public record HistoryPage(List<Checkpoint> checkpoints, Long nextBeforeSequence) {
	}

	/** Reads a latest-first page. Pass the returned cursor back with the same thread. */
	public HistoryPage listPage(RunnableConfig config, Long beforeSequence, int pageSize,
			PostgresCheckpointBlobStore blobs) {
		if (pageSize <= 0 || pageSize == Integer.MAX_VALUE) {
			throw new IllegalArgumentException("Checkpoint history page size must be positive and below Integer.MAX_VALUE");
		}
		var sql = beforeSequence == null ? SELECT_CHECKPOINT_PAGE : SELECT_CHECKPOINT_PAGE_BEFORE;
		return readHistory(sql, config, null, blobs, null, beforeSequence, pageSize);
	}

	private HistoryPage readHistory(String sql, RunnableConfig config, String id, PostgresCheckpointBlobStore blobs,
			ReadLease lease, Long beforeSequence, int pageSize) {
		long started = System.nanoTime();
		boolean success = false;
		try (Connection conn = getConnection()) {
			if (blobs != null) {
				blobs.requireDataSource(datasource);
				validateRunLease(blobs, lease);
			}
			conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
			conn.setAutoCommit(false);
			var checkpoints = new LinkedList<Checkpoint>();
			var references = new LinkedHashSet<Reference>();
			var columns = "c.state_content_type" + (pageSize > 0 ? ", c.checkpoint_seq" : "")
					+ (blobs != null ? ", c.checkpoint_revision" : "");
			var query = sql.replace("c.state_content_type", columns) + (blobs != null ? " FOR SHARE OF c" : "");
			Long nextBeforeSequence = null;
			try (var statement = conn.prepareStatement(query)) {
				statement.setString(1, threadId(config));
				if (id != null) {
					statement.setObject(2, UUID.fromString(id));
				}
				if (pageSize > 0) {
					int limitParameter = 2;
					if (beforeSequence != null) {
						statement.setLong(2, beforeSequence);
						limitParameter = 3;
					}
					statement.setInt(limitParameter, pageSize + 1);
				}
				try (var rows = statement.executeQuery()) {
					long lastSequence = 0;
					while (rows.next()) {
						if (pageSize > 0 && checkpoints.size() == pageSize) {
							nextBeforeSequence = lastSequence;
							break;
						}
						if (pageSize > 0) {
							lastSequence = rows.getLong("checkpoint_seq");
						}
						var checkpoint = readCheckpoint(rows);
						if (blobs != null) {
							checkpoint.withStorageMetadata(rows.getLong("checkpoint_revision"), null);
							references.addAll(CheckpointBlobs.references(checkpoint));
						}
						checkpoints.add(checkpoint);
					}
				}
			}
			if (blobs != null && !references.isEmpty()) {
				var reader = lease == null ? blobs.viewLease(conn) : lease;
				reader.pin(conn, references);
				checkpoints.forEach(checkpoint -> checkpoint.withStorageMetadata(checkpoint.storageRevision(), reader));
			}
			conn.commit();
			success = true;
			return new HistoryPage(List.copyOf(checkpoints), nextBeforeSequence);
		}
		catch (IOException | SQLException | ClassNotFoundException ex) {
			if (blobs != null && ex instanceof SQLException sqlException && "23503".equals(sqlException.getSQLState())) {
				blobs.observeReferenceFailure("pin");
			}
			throw new IllegalStateException("Unable to read and pin PostgreSQL checkpoint", ex);
		}
		finally {
			if (blobs != null) {
				blobs.observeRestore(started, success);
			}
		}
	}

	@Override
	protected LinkedList<Checkpoint> selectCheckpoints(String threadId) throws Exception {
		LinkedList<Checkpoint> checkpoints = new LinkedList<>();
		try (Connection conn = getConnection();
				PreparedStatement ps = conn.prepareStatement(SELECT_CHECKPOINTS)) {

			log.trace("Executing select checkpoints:\n---\n{}---", SELECT_CHECKPOINTS);
			ps.setString(1, threadId);
			try (ResultSet rs = ps.executeQuery()) {
				while (rs.next()) {
					checkpoints.add(readCheckpoint(rs));
				}
			}
		}
		catch (SQLException | IOException | ClassNotFoundException ex) {
			throw new Exception("Unable to load checkpoints", ex);
		}
		return checkpoints;
	}

	@Override
	protected Optional<Checkpoint> selectLatestCheckpoint(String threadId) throws Exception {
		try (Connection conn = getConnection();
				PreparedStatement ps = conn.prepareStatement(SELECT_LATEST_CHECKPOINT)) {

			log.trace("Executing select latest checkpoint:\n---\n{}---", SELECT_LATEST_CHECKPOINT);
			ps.setString(1, threadId);
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next()) {
					return Optional.of(readCheckpoint(rs));
				}
				return Optional.empty();
			}
		}
		catch (SQLException | IOException | ClassNotFoundException ex) {
			throw new Exception("Unable to load latest checkpoint", ex);
		}
	}

	@Override
	protected Optional<Checkpoint> selectCheckpointById(String threadId, String checkpointId) throws Exception {
		try (Connection conn = getConnection();
				PreparedStatement ps = conn.prepareStatement(SELECT_CHECKPOINT_BY_ID)) {

			log.trace("Executing select checkpoint by id:\n---\n{}---", SELECT_CHECKPOINT_BY_ID);
			ps.setString(1, threadId);
			ps.setObject(2, UUID.fromString(checkpointId), Types.OTHER);
			try (ResultSet rs = ps.executeQuery()) {
				if (rs.next()) {
					return Optional.of(readCheckpoint(rs));
				}
				return Optional.empty();
			}
		}
		catch (SQLException | IOException | ClassNotFoundException ex) {
			throw new Exception("Unable to load checkpoint", ex);
		}
	}

	@Override
	protected void insertCheckpoint(String threadId, Checkpoint checkpoint) throws Exception {
		Connection conn = null;
		try (Connection ignored = conn = getConnection()) {
			conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
			beginPostgresWrite(conn, threadId);
			insertCheckpoint(conn, threadId, checkpoint, encodeState(conn, checkpoint), false);
			conn.commit();
			log.debug("Checkpoint {} for thread {} inserted successfully.", checkpoint.getId(), threadId);
		}
		catch (SQLException | IOException ex) {
			log.error("Error inserting checkpoint with id {} in thread {}", checkpoint.getId(), threadId, ex);
			rollback(conn, checkpoint, threadId);
			throw new Exception("Unable to insert checkpoint", ex);
		}
	}

	private long insertCheckpoint(Connection conn, String threadId, Checkpoint checkpoint, EncodedCheckpoint encoded, boolean managed)
			throws Exception {
		try (var statement = conn.prepareStatement(UPSERT_THREAD)) {
			statement.setObject(1, UUID.randomUUID(), Types.OTHER);
			statement.setString(2, threadId);
			statement.executeUpdate();
		}
		// A separate statement can see the winner's newly committed thread.
		UUID threadUUID = lockActiveThread(conn, threadId)
			.orElseThrow(() -> new IllegalStateException("Thread was released concurrently: " + threadId));

		try (PreparedStatement ps = conn.prepareStatement(INSERT_CHECKPOINT + (managed ? " RETURNING checkpoint_revision" : ""))) {
			var field = 0;
			// checkpoint_id
			ps.setObject(++field,
					UUID.fromString(checkpoint.getId()),
					Types.OTHER);
			// parent_checkpoint_id
			ps.setNull(++field, Types.OTHER);
			// thread_id
			ps.setObject(++field,
					requireNonNull(threadUUID, "threadUUID cannot be null"),
					Types.OTHER);
			// node_id
			ps.setString(++field, checkpoint.getNodeId());
			// next_node_id
			ps.setString(++field, checkpoint.getNextNodeId());
			// state_data
			ps.setString(++field, encoded.json());
			// state_content_type
			ps.setString(++field, stateSerializer.contentType());

			// DB schema has DEFAULT CURRENT_TIMESTAMP for saved_at.
			// If checkpoint provides a specific time, use it. Otherwise, use current time from Java.
			// To use DB default, one would typically omit the column or pass NULL if the column definition allows it to trigger default.
			// OffsetDateTime savedAt = checkpoint.getSavedAt().orElse(OffsetDateTime.now());
			// psCheckpoint.setObject(8, savedAt);
			log.trace("Executing insert checkpoint:\n---\n{}---", INSERT_CHECKPOINT);
			if (managed) {
				try (var rows = ps.executeQuery()) {
					rows.next();
					return rows.getLong(1);
				}
			}
			ps.executeUpdate();
			return -1;
		}

	}

	@Override
	protected void updateCheckpoint(String threadId, String checkpointId, Checkpoint checkpoint) throws Exception {
		Connection conn = null;
		try (Connection ignored = conn = getConnection()) {
			conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
			beginPostgresWrite(conn, threadId);
			updateCheckpoint(conn, threadId, checkpointId, checkpoint, encodeState(conn, checkpoint), false);
			conn.commit();
			log.debug("Checkpoint with id {} for thread {} updated successfully.",
					checkpoint.getId(),
					threadId);
		}
		catch (SQLException | IOException ex) {
			log.error("Error updating checkpoint with id {} in thread {}", checkpoint.getId(), threadId, ex);
			rollback(conn, checkpoint, threadId);
			throw new Exception("Unable to update checkpoint", ex);
		}
	}

	private long updateCheckpoint(Connection conn, String threadId, String id, Checkpoint checkpoint,
			EncodedCheckpoint encoded, boolean managed) throws SQLException {
		if (lockActiveThread(conn, threadId).isEmpty()) {
			throw new NoSuchElementException("No active thread for checkpoint " + id);
		}
		String sql = UPDATE_CHECKPOINT + (managed ? " AND c.checkpoint_revision = ? RETURNING c.checkpoint_revision" : "");
		try (var statement = conn.prepareStatement(sql)) {
			statement.setObject(1, UUID.fromString(checkpoint.getId()), Types.OTHER);
			statement.setString(2, checkpoint.getNodeId());
			statement.setString(3, checkpoint.getNextNodeId());
			statement.setString(4, encoded.json());
			statement.setString(5, stateSerializer.contentType());
			statement.setString(6, threadId);
			statement.setObject(7, UUID.fromString(id), Types.OTHER);
			if (managed) {
				statement.setLong(8, checkpoint.storageRevision());
				try (var rows = statement.executeQuery()) {
					if (rows.next()) {
						return rows.getLong(1);
					}
				}
				throw new IllegalStateException("Checkpoint changed concurrently or no longer exists: " + id);
			}
			if (statement.executeUpdate() == 0) {
				throw new NoSuchElementException(format("Checkpoint with id %s not found!", id));
			}
			return -1;
		}
	}

	public RunnableConfig putWithBlobs(RunnableConfig config, Checkpoint checkpoint, PostgresCheckpointBlobStore blobs,
			Map<String, byte[]> bodies, long encodedBytes, ReadLease lease) throws Exception {
		blobs.requireDataSource(datasource);
		validateRunLease(blobs, lease);
		int retained = checkpointsNumRetained(config).orElse(0);
		return putUsing(config, checkpoint, (thread, id) -> {
			long started = System.nanoTime();
			PostgresCheckpointBlobStore.WriteStats committed = null;
			int stateBytes = 0;
			try (var conn = getConnection()) {
				conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
				beginPostgresWrite(conn, thread);
				try {
					var encoded = encodeState(conn, checkpoint);
					stateBytes = encoded.stateBytes();
					var references = encoded.references();
					var stats = blobs.ensureVersions(conn, references, bodies);
					long revision = id == null ? insertCheckpoint(conn, thread, checkpoint, encoded, true)
							: updateCheckpoint(conn, thread, id, checkpoint, encoded, true);
					ReadLease reader = null;
					if (lease != null || !references.isEmpty()) {
						reader = lease != null ? lease : blobs.viewLease(conn);
						reader.pin(conn, references);
					}
					if (retained > 0) {
						pruneCheckpointHistory(conn, thread, retained);
					}
					conn.commit();
					committed = stats;
					checkpoint.withStorageMetadata(revision, reader);
				}
				catch (Exception ex) {
					rollback(conn, checkpoint, thread);
					if (ex instanceof SQLException sqlException && "23503".equals(sqlException.getSQLState())) {
						blobs.observeReferenceFailure("commit");
					}
					throw ex;
				}
			}
			finally {
				blobs.observeWrite(started, stateBytes, encodedBytes, committed);
			}
		}, false);
	}

	public record ForkWrite(PostgresSaver saver, RunnableConfig config, Checkpoint checkpoint,
			PostgresCheckpointBlobStore blobs, Map<String, byte[]> bodies, long encodedBytes, boolean isolatedChild) {
	}

	private record ForkStats(ForkWrite write, long started, int stateBytes, PostgresCheckpointBlobStore.WriteStats stats) {
	}

	/** Atomically appends the fork and its isolated children, using each graph's own serializer. */
	public void appendFork(List<ForkWrite> writes) throws Exception {
		var targets = new LinkedHashSet<String>();
		for (var write : writes) {
			if (write.saver().datasource != datasource) {
				throw new IllegalArgumentException("A PostgreSQL checkpoint fork requires the same DataSource for every child");
			}
			if (write.blobs() != null) {
				write.blobs().requireDataSource(datasource);
			}
			if (!targets.add(threadId(write.config()))) {
				throw new IllegalArgumentException("Checkpoint fork requires distinct destination threads");
			}
		}
		var observations = new ArrayList<ForkStats>();
		try (var conn = getConnection()) {
			conn.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
			conn.setAutoCommit(false);
			try {
				for (var write : writes.stream().sorted(Comparator.comparing(entry -> threadId(entry.config()))).toList()) {
					var saver = write.saver();
					var thread = threadId(write.config());
					saver.lockExecutionThread(conn, thread);
					if (!saver.fenceExecutionLease(conn, write.config(), thread)) {
						saver.requireNoActiveExecution(conn, thread);
					}
					if (write.isolatedChild() && saver.lockActiveThread(conn, thread).isPresent()) {
						throw new IllegalStateException("Checkpoint fork child thread already exists: " + thread);
					}
				}
				for (var write : writes) {
					var saver = write.saver();
					var thread = threadId(write.config());
					long started = System.nanoTime();
					var encoded = saver.encodeState(conn, write.checkpoint());
					if (write.blobs() != null) {
						var stats = write.blobs().ensureVersions(conn, encoded.references(), write.bodies());
						observations.add(new ForkStats(write, started, encoded.stateBytes(), stats));
					}
					saver.insertCheckpoint(conn, thread, write.checkpoint(), encoded, false);
					if (!write.isolatedChild()) {
						var retained = saver.checkpointsNumRetained(write.config());
						if (retained.isPresent()) {
							saver.pruneCheckpointHistory(conn, thread, retained.get());
						}
					}
				}
				conn.commit();
			}
			catch (Exception failure) {
				try {
					conn.rollback();
				}
				catch (SQLException rollbackFailure) {
					failure.addSuppressed(rollbackFailure);
				}
				observations.forEach(stat -> stat.write().blobs()
						.observeWrite(stat.started(), stat.stateBytes(), stat.write().encodedBytes(), null));
				throw failure;
			}
		}
		writes.forEach(write -> write.saver().invalidateLatestCheckpoint(threadId(write.config())));
		observations.forEach(stat -> stat.write().blobs()
				.observeWrite(stat.started(), stat.stateBytes(), stat.write().encodedBytes(), stat.stats()));
	}

	private void pruneCheckpointHistory(Connection connection, String thread, int retained) throws SQLException {
		// The active thread row is still locked by this transaction's write.
		try (var statement = connection.prepareStatement("""
				DELETE FROM GraphCheckpoint WHERE checkpoint_seq IN (
				    SELECT c.checkpoint_seq FROM GraphCheckpoint c JOIN GraphThread t ON c.thread_id = t.thread_id
				    WHERE t.thread_name = ? AND t.is_released = FALSE
				    ORDER BY c.checkpoint_seq DESC OFFSET ?
				)
				AND NOT EXISTS (SELECT 1 FROM graph_checkpoint_child_ref r
				    WHERE r.child_checkpoint_id = GraphCheckpoint.checkpoint_id)
				""")) {
			statement.setString(1, thread);
			statement.setInt(2, retained);
			statement.executeUpdate();
		}
	}

	private void validateRunLease(PostgresCheckpointBlobStore blobs, ReadLease lease) {
		if (lease != null && !blobs.ownsRunLease(lease)) {
			throw new IllegalArgumentException("Checkpoint requires an open read lease from the same blob store");
		}
	}

	/**
	 * Deletes one bounded batch of archives in this schema with known archive times.
	 * Use only with an explicit checkpoint retention policy. Cascades remove checkpoint
	 * references, and blob collection observes its own lease and grace rules.
	 */
	public int pruneArchivedThreads(Duration retention, int batchSize) throws SQLException {
		if (retention.toMillis() <= 0 || batchSize <= 0) {
			throw new IllegalArgumentException("Archive retention and batch size must be positive");
		}
		try (var connection = getConnection(); var statement = connection.prepareStatement("""
				DELETE FROM GraphThread WHERE thread_id IN (
				    SELECT t.thread_id FROM GraphThread t
				    WHERE t.is_released AND t.archived_at <= clock_timestamp() - ? * interval '1 millisecond'
				      AND NOT EXISTS (SELECT 1 FROM GraphCheckpoint child
				          JOIN graph_checkpoint_child_ref r ON r.child_checkpoint_id = child.checkpoint_id
				          WHERE child.thread_id = t.thread_id)
				    ORDER BY archived_at, thread_id LIMIT ? FOR UPDATE SKIP LOCKED)
				""")) {
			statement.setLong(1, retention.toMillis());
			statement.setInt(2, batchSize);
			int count = statement.executeUpdate();
			if (!connection.getAutoCommit()) {
				connection.commit();
			}
			return count;
		}
	}

	@Override
	protected void deleteCheckpoints(String threadId, Collection<String> checkpointIds) throws Exception {
		if (checkpointIds.isEmpty()) {
			return;
		}
		try (Connection conn = getConnection();
				PreparedStatement ps = conn.prepareStatement(
						DELETE_CHECKPOINTS.formatted(String.join(", ", Collections.nCopies(checkpointIds.size(), "?"))))) {
			beginPostgresWrite(conn, threadId);
			if (lockActiveThread(conn, threadId).isEmpty()) {
				conn.commit();
				return;
			}
			ps.setString(1, threadId);
			int index = 2;
			for (String checkpointId : checkpointIds) {
				ps.setObject(index++, UUID.fromString(checkpointId), Types.OTHER);
			}
			ps.executeUpdate();
			conn.commit();
		}
		catch (SQLException ex) {
			throw new Exception("Unable to delete retained checkpoints", ex);
		}
	}

	@Override
	protected void releaseThread(String threadId) throws Exception {
		releaseAndReadCheckpoints(threadId);
	}

	@Override
	protected LinkedList<Checkpoint> releaseAndReadCheckpoints(String threadId) throws Exception {
		try (var connection = getConnection()) {
			connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
			beginPostgresWrite(connection, threadId);
			var id = lockActiveThread(connection, threadId).orElseThrow(
					() -> new IllegalStateException(format("Thread '%s' not found or already released", threadId)));
			try (var archive = connection.prepareStatement(RELEASE_THREAD)) {
				archive.setObject(1, id);
				if (archive.executeUpdate() != 1) {
					throw new IllegalStateException(format("Thread '%s' was already released", threadId));
				}
			}
			var checkpoints = new LinkedList<Checkpoint>();
			try (var select = connection.prepareStatement(SELECT_RELEASED_CHECKPOINTS)) {
				select.setObject(1, id);
				try (var rows = select.executeQuery()) {
					while (rows.next()) {
						checkpoints.add(readCheckpoint(rows));
					}
				}
			}
			connection.commit();
			return checkpoints;
		}
		catch (SQLException ex) {
			log.error("Error releasing thread {}", threadId, ex);
			throw new Exception("Unable to release checkpoint", ex);
		}
	}

	@Override
	protected void lockExecutionThread(Connection connection, String threadId) throws SQLException {
		try (var lock = connection.prepareStatement("""
				SELECT pg_advisory_xact_lock(hashtextextended(to_regclass('GraphThread')::oid::text || ':' || ?, 735019))
				""")) {
			lock.setString(1, threadId);
			lock.executeQuery().close();
		}
	}

	private void beginPostgresWrite(Connection connection, String threadId) throws SQLException {
		connection.setAutoCommit(false);
		lockExecutionThread(connection, threadId);
		beginCheckpointWrite(connection);
		if (hasBoundWriteLease()) {
			return;
		}
		requireNoActiveExecution(connection, threadId);
	}

	private void requireNoActiveExecution(Connection connection, String threadId) throws SQLException {
		if (createOption == CreateOption.CREATE_NONE) {
			try (var statement = connection.createStatement();
					var rows = statement.executeQuery("SELECT to_regclass('graph_execution_lease') IS NOT NULL")) {
				rows.next();
				if (!rows.getBoolean(1)) {
					return;
				}
			}
		}
		try (var active = connection.prepareStatement("""
				SELECT 1 FROM graph_execution_lease WHERE thread_name = ? AND expires_at > clock_timestamp()
				""")) {
			active.setString(1, threadId);
			try (var rows = active.executeQuery()) {
				if (rows.next()) {
					throw new IllegalStateException("A durable graph execution is already active for thread '" + threadId + "'");
				}
			}
		}
	}

	@Override
	public ExecutionLease acquireExecutionLease(RunnableConfig config) throws SQLException {
		return acquireJdbcExecutionLease(config, "clock_timestamp()",
				"clock_timestamp() + INTERVAL '%d seconds'".formatted(EXECUTION_LEASE_SECONDS));
	}

	@Override
	protected Connection openLeaseConnection() throws SQLException {
		return getConnection();
	}

	/**
	 * Datasource connection
	 *
	 * @return Datasource connection
	 * @throws SQLException exception
	 */
	protected Connection getConnection() throws SQLException {
		return datasource.getConnection();
	}

	/**
	 * A builder for PostgresSaver.
	 */
	public static class Builder {
		public StateSerializer stateSerializer;
		private String host;
		private Integer port;
		private String user;
		private String password;
		private String database;
		private DataSource datasource;

		// New CreateOption field with default value
		private CreateOption createOption = CreateOption.CREATE_IF_NOT_EXISTS;

		private int maxCachedThreads = 1024;

		// Legacy fields for backward compatibility
		private boolean createTables;
		private boolean dropTablesFirst;

		/**
		 * Sets the maximum number of latest checkpoints retained in memory.
		 * @param maxCachedThreads max cached threads, or 0 to disable the cache
		 * @return this builder
		 */
		public Builder maxCachedThreads(int maxCachedThreads) {
			if (maxCachedThreads < 0) {
				throw new IllegalArgumentException("maxCachedThreads must be greater than or equal to 0");
			}
			this.maxCachedThreads = maxCachedThreads;
			return this;
		}

		public Builder stateSerializer(StateSerializer stateSerializer) {
			this.stateSerializer = stateSerializer;
			return this;
		}

		public Builder host(String host) {
			this.host = host;
			return this;
		}

		public Builder port(Integer port) {
			this.port = port;
			return this;
		}

		public Builder user(String user) {
			this.user = user;
			return this;
		}

		public Builder password(String password) {
			this.password = password;
			return this;
		}

		public Builder database(String database) {
			this.database = database;
			return this;
		}

		/**
		 * Sets the create option for table initialization.
		 * @param createOption the create option (CREATE_NONE, CREATE_IF_NOT_EXISTS, CREATE_OR_REPLACE)
		 * @return this builder
		 */
		public Builder createOption(CreateOption createOption) {
			this.createOption = createOption;
			return this;
		}

		/**
		 * @deprecated Use {@link #createOption(CreateOption)} instead.
		 * Sets whether to create tables on initialization.
		 * @param createTables true to create tables
		 * @return this builder
		 */
		@Deprecated
		public Builder createTables(boolean createTables) {
			this.createTables = createTables;
			// Convert to CreateOption for backward compatibility
			if (!createTables) {
				this.createOption = CreateOption.CREATE_NONE;
			}
			return this;
		}

		/**
		 * Sets the DataSource directly. This is useful for testing or when you want to
		 * provide a pre-configured DataSource instead of building one from host/port/user/password.
		 * @param datasource the DataSource to use
		 * @return this builder
		 */
		public Builder datasource(DataSource datasource) {
			this.datasource = datasource;
			return this;
		}

		/**
		 * @deprecated Use {@link #createOption(CreateOption)} instead.
		 * Sets whether to drop tables before creating them.
		 * @param dropTablesFirst true to drop tables first
		 * @return this builder
		 */
		@Deprecated
		public Builder dropTablesFirst(boolean dropTablesFirst) {
			this.dropTablesFirst = dropTablesFirst;
			// Convert to CreateOption for backward compatibility
			if (dropTablesFirst && this.createOption != CreateOption.CREATE_NONE) {
				this.createOption = CreateOption.CREATE_OR_REPLACE;
			}
			return this;
		}

		private String requireNotBlank(String value, String name) {
			if (requireNonNull(value, format("'%s' cannot be null", name)).isBlank()) {
				throw new IllegalArgumentException(format("'%s' cannot be blank", name));
			}
			return value;
		}

		public PostgresSaver build() {
			if (stateSerializer == null) {
				log.info("No StateSerializer for saver provided, using default SpringAiJacksonStateSerializer, please make sure saver uses the same serializer of the graph.");
				this.stateSerializer = StateGraph.DEFAULT_JACKSON_SERIALIZER;
			}

			// If datasource is already set (e.g., for testing), use it directly
			if (datasource == null) {
				if (port == null || port <= 0) {
					throw new IllegalArgumentException("port must be greater than 0");
				}
				var ds = new PGSimpleDataSource();
				ds.setDatabaseName(requireNotBlank(database, "database"));
				ds.setUser(requireNotBlank(user, "user"));
				ds.setPassword(requireNonNull(password, "password cannot be null"));
				ds.setPortNumbers(new int[] {port});
				ds.setServerNames(new String[] {requireNotBlank(host, "host")});
				datasource = ds;
			}

			try {
				return new PostgresSaver(this);
			}
			catch (SQLException e) {
				throw new RuntimeException(e);
			}
		}
	}
}
