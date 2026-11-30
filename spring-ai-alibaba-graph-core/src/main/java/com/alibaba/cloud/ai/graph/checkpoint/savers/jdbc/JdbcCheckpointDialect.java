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

import java.sql.Connection;
import java.sql.SQLException;

/** SQL differences used by managed JDBC checkpoint storage. */
public enum JdbcCheckpointDialect {

	MYSQL("mysql", "UTC_TIMESTAMP(6)", "CURRENT_TIMESTAMP(6)"),
	ORACLE("oracle", "SYSTIMESTAMP", "SYSTIMESTAMP");

	private final String backend;
	private final String clock;
	private final String executionClock;

	JdbcCheckpointDialect(String backend, String clock, String executionClock) {
		this.backend = backend;
		this.clock = clock;
		this.executionClock = executionClock;
	}

	String backend() {
		return backend;
	}

	String clock() {
		return clock;
	}

	String executionClock() {
		return executionClock;
	}

	String timeWithMillis(boolean later) {
		return this == MYSQL ? "TIMESTAMPADD(MICROSECOND, " + (later ? "" : "-") + "? * 1000, UTC_TIMESTAMP(6))"
				: "SYSTIMESTAMP " + (later ? "+" : "-") + " NUMTODSINTERVAL(? / 1000, 'SECOND')";
	}

	String rows(String count) {
		return this == MYSQL ? " LIMIT " + count : " FETCH FIRST " + count + " ROWS ONLY";
	}

	String skipRows() {
		return this == MYSQL ? " LIMIT 18446744073709551615 OFFSET ?" : " OFFSET ? ROWS";
	}

	String activeThread(String qualifier) {
		return this == MYSQL ? qualifier + "active_thread_name = ?"
				: qualifier + "thread_name = ? AND " + qualifier + "is_released = FALSE";
	}

	String checkpointProjection() {
		return "SELECT c.checkpoint_id, c.node_id, c.next_node_id, "
				+ (this == MYSQL ? "JSON_UNQUOTE(JSON_EXTRACT(c.state_data, '$.binaryPayload'))"
						: "c.state_data, c.state_content_type")
				+ ", c.checkpoint_revision, c.checkpoint_seq";
	}

	String lockReference() {
		return this == MYSQL ? " FOR SHARE" : " FOR UPDATE";
	}

	String insertCheckpoint() {
		return "INSERT INTO GRAPH_CHECKPOINT(checkpoint_id, node_id, next_node_id, state_data, "
				+ (this == ORACLE ? "state_content_type, " : "") + "thread_id)"
				+ " SELECT ?, ?, ?, ?, " + (this == ORACLE ? "?, " : "")
				+ "thread_id FROM GRAPH_THREAD WHERE " + activeThread("");
	}

	String updateCheckpoint() {
		String set = "SET checkpoint_id = ?, node_id = ?, next_node_id = ?, state_data = ?";
		return this == MYSQL ? "UPDATE GRAPH_CHECKPOINT c JOIN GRAPH_THREAD t ON t.thread_id = c.thread_id "
				+ set + " WHERE " + activeThread("t.") + " AND c.checkpoint_id = ?"
				: "UPDATE GRAPH_CHECKPOINT c " + set + ", state_content_type = ? WHERE "
				+ activeCheckpointThread() + " AND c.checkpoint_id = ?";
	}

	String deleteCheckpoint() {
		return this == MYSQL ? "DELETE c FROM GRAPH_CHECKPOINT c JOIN GRAPH_THREAD t ON t.thread_id = c.thread_id"
				+ " WHERE " + activeThread("t.") + " AND c.checkpoint_id = ? "
				: "DELETE FROM GRAPH_CHECKPOINT c WHERE " + activeCheckpointThread() + " AND c.checkpoint_id = ? ";
	}

	private String activeCheckpointThread() {
		return "EXISTS (SELECT 1 FROM GRAPH_THREAD t WHERE t.thread_id = c.thread_id AND " + activeThread("t.") + ")";
	}

	String upsertThread() {
		return this == MYSQL ? """
				INSERT INTO GRAPH_THREAD(thread_id, thread_name, is_released) VALUES (?, ?, FALSE)
				ON DUPLICATE KEY UPDATE thread_id = thread_id
				""" : """
				MERGE INTO GRAPH_THREAD t USING (SELECT ? thread_id, ? thread_name FROM DUAL) n
				ON (t.thread_name = n.thread_name AND t.is_released = FALSE)
				WHEN NOT MATCHED THEN INSERT (thread_id, thread_name, is_released)
				VALUES (n.thread_id, n.thread_name, FALSE)
				""";
	}

	String upsertPin() {
		return this == MYSQL ? """
				INSERT INTO GRAPH_CHECKPOINT_BLOB_PIN(lease_id, namespace, version) VALUES (?, ?, ?)
				ON DUPLICATE KEY UPDATE lease_id = lease_id
				""" : """
				MERGE INTO GRAPH_CHECKPOINT_BLOB_PIN p
				USING (SELECT ? lease_id, ? namespace, ? version FROM DUAL) n
				ON (p.lease_id = n.lease_id AND p.namespace = n.namespace AND p.version = n.version)
				WHEN NOT MATCHED THEN INSERT (lease_id, namespace, version)
				VALUES (n.lease_id, n.namespace, n.version)
				""";
	}

	String enableCollection() {
		return this == MYSQL ? """
				INSERT INTO GRAPH_CHECKPOINT_GC_ENABLED(namespace) VALUES (?)
				ON DUPLICATE KEY UPDATE namespace = namespace
				""" : """
				MERGE INTO GRAPH_CHECKPOINT_GC_ENABLED g USING (SELECT ? namespace FROM DUAL) n
				ON (g.namespace = n.namespace)
				WHEN NOT MATCHED THEN INSERT (namespace) VALUES (n.namespace)
				""";
	}

	String expireLeases() {
		String eligible = "WHERE expires_at <= " + clock + " ORDER BY expires_at" + rows("?");
		return this == MYSQL ? "DELETE FROM GRAPH_CHECKPOINT_BLOB_LEASE " + eligible
				: "DELETE FROM GRAPH_CHECKPOINT_BLOB_LEASE WHERE lease_id IN "
				+ "(SELECT lease_id FROM GRAPH_CHECKPOINT_BLOB_LEASE " + eligible + ")";
	}

	String orphanAgeSeconds() {
		return this == MYSQL ? "TIMESTAMPDIFF(SECOND, MIN(b.orphaned_at), UTC_TIMESTAMP(6))"
				: "(CAST(SYS_EXTRACT_UTC(SYSTIMESTAMP) AS DATE)"
				+ " - CAST(SYS_EXTRACT_UTC(MIN(b.orphaned_at)) AS DATE)) * 86400";
	}

	boolean lockGuard(Connection connection, boolean exclusive) throws SQLException {
		try (var statement = connection.createStatement()) {
			if (this == ORACLE) {
				statement.execute("LOCK TABLE GRAPH_CHECKPOINT_GUARD IN "
						+ (exclusive ? "EXCLUSIVE" : "ROW SHARE") + " MODE");
			}
			String lock = this == MYSQL ? (exclusive ? " FOR UPDATE" : " FOR SHARE") : "";
			try (var rows = statement.executeQuery(
					"SELECT managed_only FROM GRAPH_CHECKPOINT_GUARD WHERE singleton = 1" + lock)) {
				if (!rows.next()) {
					throw new SQLException("Managed JDBC checkpoint schema has not been initialized");
				}
				return rows.getBoolean(1);
			}
		}
	}

	boolean isDuplicate(SQLException ex) {
		return ex.getErrorCode() == (this == MYSQL ? 1062 : 1);
	}

	void lockExecutionThread(Connection connection, String thread) throws SQLException {
		if (this == MYSQL) {
			try (var statement = connection.prepareStatement("""
					INSERT INTO GRAPH_CHECKPOINT_THREAD_LOCK(thread_name) VALUES (?)
					ON DUPLICATE KEY UPDATE thread_name = thread_name
					""")) {
				statement.setString(1, thread);
				statement.executeUpdate();
			}
			return;
		}
		if (lockOracleThread(connection, thread)) {
			return;
		}
		try (var statement = connection.prepareStatement(
				"INSERT INTO GRAPH_CHECKPOINT_THREAD_LOCK(thread_name) VALUES (?)")) {
			statement.setString(1, thread);
			statement.executeUpdate();
		}
		catch (SQLException ex) {
			if (!isDuplicate(ex) || !lockOracleThread(connection, thread)) {
				throw ex;
			}
		}
	}

	private static boolean lockOracleThread(Connection connection, String thread) throws SQLException {
		try (var statement = connection.prepareStatement(
				"SELECT thread_name FROM GRAPH_CHECKPOINT_THREAD_LOCK WHERE thread_name = ? FOR UPDATE")) {
			statement.setString(1, thread);
			try (var rows = statement.executeQuery()) {
				return rows.next();
			}
		}
	}

	static void begin(Connection connection) throws SQLException {
		connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
		connection.setAutoCommit(false);
	}

	static void rollback(Connection connection, Exception failure) {
		try {
			connection.rollback();
		}
		catch (SQLException rollbackFailure) {
			failure.addSuppressed(rollbackFailure);
		}
	}

}
