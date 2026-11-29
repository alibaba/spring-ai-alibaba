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

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

final class MysqlCheckpointSchema {

	private static final List<String> TABLES = List.of(
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_GUARD (
			    singleton INT PRIMARY KEY,
			    managed_only BOOLEAN NOT NULL DEFAULT FALSE
			) ENGINE=InnoDB
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_THREAD_LOCK (
			    thread_name VARCHAR(255) PRIMARY KEY
			) ENGINE=InnoDB
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_BLOB (
			    namespace VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
			    version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
			    body LONGBLOB NOT NULL,
			    body_bytes BIGINT NOT NULL,
			    orphaned_at DATETIME(6),
			    PRIMARY KEY(namespace, version),
			    INDEX GRAPH_BLOB_ORPHAN (namespace, orphaned_at, version)
			) ENGINE=InnoDB
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_BLOB_REF (
			    checkpoint_seq BIGINT NOT NULL,
			    namespace VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
			    version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
			    PRIMARY KEY(checkpoint_seq, namespace, version),
			    FOREIGN KEY(checkpoint_seq) REFERENCES GRAPH_CHECKPOINT(checkpoint_seq) ON DELETE CASCADE,
			    FOREIGN KEY(namespace, version) REFERENCES GRAPH_CHECKPOINT_BLOB(namespace, version)
			) ENGINE=InnoDB
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_CHILD_REF (
			    parent_seq BIGINT NOT NULL,
			    child_seq BIGINT NOT NULL,
			    PRIMARY KEY(parent_seq, child_seq),
			    FOREIGN KEY(parent_seq) REFERENCES GRAPH_CHECKPOINT(checkpoint_seq) ON DELETE CASCADE,
			    FOREIGN KEY(child_seq) REFERENCES GRAPH_CHECKPOINT(checkpoint_seq)
			) ENGINE=InnoDB
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_BLOB_LEASE (
			    lease_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
			    expires_at DATETIME(6) NOT NULL,
			    INDEX GRAPH_BLOB_LEASE_EXPIRY (expires_at, lease_id)
			) ENGINE=InnoDB
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_BLOB_PIN (
			    lease_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
			    namespace VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL,
			    version VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
			    PRIMARY KEY(lease_id, namespace, version),
			    FOREIGN KEY(lease_id) REFERENCES GRAPH_CHECKPOINT_BLOB_LEASE(lease_id) ON DELETE CASCADE,
			    FOREIGN KEY(namespace, version) REFERENCES GRAPH_CHECKPOINT_BLOB(namespace, version)
			) ENGINE=InnoDB
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_GC_ENABLED (
			    namespace VARCHAR(191) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin PRIMARY KEY
			) ENGINE=InnoDB
			""");

	private MysqlCheckpointSchema() {
	}

	static void lockInstallation(Statement statement) throws SQLException {
		try (var rows = statement.executeQuery(
				"SELECT GET_LOCK(SHA2(CONCAT('graph-checkpoint-ddl:', DATABASE()), 256), 30)")) {
			if (!rows.next() || rows.getInt(1) != 1) {
				throw new SQLException("Cannot lock MySQL checkpoint schema installation");
			}
		}
	}

	static void unlockInstallation(Statement statement) throws SQLException {
		statement.execute("DO RELEASE_LOCK(SHA2(CONCAT('graph-checkpoint-ddl:', DATABASE()), 256))");
	}

	static void install(Connection connection, Statement statement) throws SQLException {
		requireInnoDb(statement);
		addColumn(connection, statement, "GRAPH_CHECKPOINT", "checkpoint_revision", "BIGINT NOT NULL DEFAULT 0");
		addColumn(connection, statement, "GRAPH_THREAD", "archived_at", "DATETIME(6) NULL");

		for (String ddl : TABLES) {
			statement.execute(ddl);
		}
		statement.execute("""
				INSERT INTO GRAPH_CHECKPOINT_GUARD(singleton) VALUES (1)
				ON DUPLICATE KEY UPDATE singleton = singleton
				""");
		installTrigger(connection, statement, "INSERT", "");
		installTrigger(connection, statement, "UPDATE", "SET NEW.checkpoint_revision = OLD.checkpoint_revision + 1;");
	}

	private static void requireInnoDb(Statement statement) throws SQLException {
		try (var rows = statement.executeQuery("""
				SELECT COUNT(*) FROM information_schema.tables
				WHERE table_schema = DATABASE() AND table_name IN ('GRAPH_THREAD', 'GRAPH_CHECKPOINT', 'graph_execution_lease')
				AND engine = 'InnoDB'
				""")) {
			rows.next();
			if (rows.getInt(1) != 3) {
				throw new SQLException("Managed MySQL checkpoints require all checkpoint and lease tables to use InnoDB");
			}
		}
	}

	private static void addColumn(Connection connection, Statement statement, String table, String column, String type)
			throws SQLException {
		try (var check = connection.prepareStatement("""
				SELECT 1 FROM information_schema.columns
				WHERE table_schema = DATABASE() AND table_name = ? AND column_name = ?
				""")) {
			check.setString(1, table);
			check.setString(2, column);
			try (var rows = check.executeQuery()) {
				if (!rows.next()) {
					statement.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
				}
			}
		}
	}

	private static void installTrigger(Connection connection, Statement statement, String event, String revision)
			throws SQLException {
		String name = "graph_checkpoint_guard_" + event;
		try (var check = connection.prepareStatement("""
				SELECT 1 FROM information_schema.triggers WHERE trigger_schema = DATABASE() AND trigger_name = ?
				""")) {
			check.setString(1, name);
			try (var rows = check.executeQuery()) {
				if (rows.next()) {
					return;
				}
			}
		}
		statement.execute("""
				CREATE TRIGGER %s BEFORE %s ON GRAPH_CHECKPOINT FOR EACH ROW
				BEGIN
				    DECLARE managed_only BOOLEAN;
				    SELECT g.managed_only INTO managed_only FROM GRAPH_CHECKPOINT_GUARD g WHERE singleton = 1 FOR SHARE;
				    IF managed_only AND NOT (JSON_UNQUOTE(JSON_EXTRACT(NEW.state_data, '$.managedCheckpoint')) <=> 'true') THEN
				        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'MySQL checkpoint requires a managed writer';
				    END IF;
				    %s
				END
				""".formatted(name, event, revision));
	}

	static void drop(Statement statement) throws SQLException {
		statement.execute("DROP TABLE IF EXISTS GRAPH_CHECKPOINT_BLOB_PIN, GRAPH_CHECKPOINT_BLOB_REF, "
				+ "GRAPH_CHECKPOINT_CHILD_REF");
		statement.execute("DROP TABLE IF EXISTS GRAPH_CHECKPOINT_BLOB_LEASE, GRAPH_CHECKPOINT_BLOB, "
				+ "GRAPH_CHECKPOINT_THREAD_LOCK, GRAPH_CHECKPOINT_GC_ENABLED");
		// Drop the checkpoint triggers before removing their guard table.
		statement.execute("DROP TRIGGER IF EXISTS graph_checkpoint_guard_INSERT");
		statement.execute("DROP TRIGGER IF EXISTS graph_checkpoint_guard_UPDATE");
		statement.execute("DROP TABLE IF EXISTS GRAPH_CHECKPOINT_GUARD");
	}

	/**
	 * Pins/commits take the shared side. GC and the writer cutover use the exclusive
	 * side and see a fresh READ COMMITTED view after all in-flight publishers drain.
	 */
	static boolean lockGuard(Connection connection, boolean exclusive) throws SQLException {
		try (var statement = connection.createStatement(); var rows = statement.executeQuery(
				"SELECT managed_only FROM GRAPH_CHECKPOINT_GUARD WHERE singleton = 1 "
						+ (exclusive ? "FOR UPDATE" : "FOR SHARE"))) {
			if (!rows.next()) {
				throw new SQLException("Managed MySQL checkpoint schema has not been initialized");
			}
			return rows.getBoolean(1);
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
