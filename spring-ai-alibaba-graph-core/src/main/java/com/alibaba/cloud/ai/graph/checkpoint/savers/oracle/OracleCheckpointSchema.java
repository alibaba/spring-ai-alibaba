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
package com.alibaba.cloud.ai.graph.checkpoint.savers.oracle;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

final class OracleCheckpointSchema {

	private static final String REVISION_TRIGGER = "GRAPH_CHECKPOINT_GUARD_WRITE";

	private static final List<String> MANAGED_TABLES = List.of(
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_GUARD (
			    singleton NUMBER(1) PRIMARY KEY,
			    managed_only BOOLEAN DEFAULT FALSE NOT NULL
			)
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_THREAD_LOCK (
			    thread_name VARCHAR2(255) PRIMARY KEY
			)
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_BLOB (
			    namespace VARCHAR2(191 CHAR) NOT NULL,
			    version VARCHAR2(64 CHAR) NOT NULL,
			    body BLOB NOT NULL,
			    body_bytes NUMBER(19) NOT NULL,
			    orphaned_at TIMESTAMP(6) WITH TIME ZONE,
			    PRIMARY KEY(namespace, version)
			)
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_BLOB_REF (
			    checkpoint_seq NUMBER(19) NOT NULL,
			    namespace VARCHAR2(191 CHAR) NOT NULL,
			    version VARCHAR2(64 CHAR) NOT NULL,
			    PRIMARY KEY(checkpoint_seq, namespace, version),
			    FOREIGN KEY(checkpoint_seq) REFERENCES GRAPH_CHECKPOINT(checkpoint_seq) ON DELETE CASCADE,
			    FOREIGN KEY(namespace, version) REFERENCES GRAPH_CHECKPOINT_BLOB(namespace, version)
			)
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_CHILD_REF (
			    parent_seq NUMBER(19) NOT NULL,
			    child_seq NUMBER(19) NOT NULL,
			    PRIMARY KEY(parent_seq, child_seq),
			    FOREIGN KEY(parent_seq) REFERENCES GRAPH_CHECKPOINT(checkpoint_seq) ON DELETE CASCADE,
			    FOREIGN KEY(child_seq) REFERENCES GRAPH_CHECKPOINT(checkpoint_seq)
			)
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_BLOB_LEASE (
			    lease_id VARCHAR2(36) PRIMARY KEY,
			    expires_at TIMESTAMP(6) WITH TIME ZONE NOT NULL
			)
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_BLOB_PIN (
			    lease_id VARCHAR2(36) NOT NULL,
			    namespace VARCHAR2(191 CHAR) NOT NULL,
			    version VARCHAR2(64 CHAR) NOT NULL,
			    PRIMARY KEY(lease_id, namespace, version),
			    FOREIGN KEY(lease_id) REFERENCES GRAPH_CHECKPOINT_BLOB_LEASE(lease_id) ON DELETE CASCADE,
			    FOREIGN KEY(namespace, version) REFERENCES GRAPH_CHECKPOINT_BLOB(namespace, version)
			)
			""",
			"""
			CREATE TABLE IF NOT EXISTS GRAPH_CHECKPOINT_GC_ENABLED (
			    namespace VARCHAR2(191 CHAR) PRIMARY KEY
			)
			""");

	private static final List<String> MANAGED_INDEXES = List.of(
			"CREATE UNIQUE INDEX IF NOT EXISTS GRAPH_CP_ACTIVE_THREAD ON GRAPH_THREAD "
					+ "(CASE WHEN is_released = FALSE THEN thread_name END)",
			"CREATE INDEX IF NOT EXISTS GRAPH_CP_THREAD_SEQ ON GRAPH_CHECKPOINT(thread_id, checkpoint_seq DESC)",
			"CREATE INDEX IF NOT EXISTS GRAPH_CP_ARCHIVE_AGE ON GRAPH_THREAD(is_released, archived_at, thread_id)",
			"CREATE INDEX IF NOT EXISTS GRAPH_BLOB_ORPHAN ON GRAPH_CHECKPOINT_BLOB(namespace, orphaned_at, version)",
			"CREATE INDEX IF NOT EXISTS GRAPH_BLOB_REF_VERSION ON GRAPH_CHECKPOINT_BLOB_REF(namespace, version)",
			"CREATE INDEX IF NOT EXISTS GRAPH_BLOB_PIN_VERSION ON GRAPH_CHECKPOINT_BLOB_PIN(namespace, version)",
			"CREATE INDEX IF NOT EXISTS GRAPH_CP_CHILD_LINK ON GRAPH_CHECKPOINT_CHILD_REF(child_seq)",
			"CREATE INDEX IF NOT EXISTS GRAPH_CP_LEASE_EXPIRY ON GRAPH_CHECKPOINT_BLOB_LEASE(expires_at, lease_id)");

	private OracleCheckpointSchema() {
	}

	/** Run by the migration principal once per schema before managed app instances start. */
	static void install(Connection connection, Statement statement) throws SQLException {
		addColumn(connection, statement, "GRAPH_CHECKPOINT", "CHECKPOINT_SEQ", "NUMBER(19)");
		addColumn(connection, statement, "GRAPH_CHECKPOINT", "CHECKPOINT_REVISION", "NUMBER(19) DEFAULT 0 NOT NULL");
		addColumn(connection, statement, "GRAPH_THREAD", "ARCHIVED_AT", "TIMESTAMP(6) WITH TIME ZONE");
		if (!exists(connection, "SELECT 1 FROM user_constraints WHERE constraint_name = ?", "GRAPH_CP_SEQUENCE_UQ")) {
			statement.execute("ALTER TABLE GRAPH_CHECKPOINT ADD CONSTRAINT GRAPH_CP_SEQUENCE_UQ UNIQUE (checkpoint_seq)");
		}
		statement.execute("CREATE SEQUENCE IF NOT EXISTS GRAPH_CHECKPOINT_ORDER START WITH 1 ORDER");
		for (String ddl : MANAGED_TABLES) {
			statement.execute(ddl);
		}
		statement.execute("""
				MERGE INTO GRAPH_CHECKPOINT_GUARD g USING (SELECT 1 singleton FROM DUAL) n
				ON (g.singleton = n.singleton)
				WHEN NOT MATCHED THEN INSERT (singleton, managed_only) VALUES (1, FALSE)
				""");
		for (String ddl : MANAGED_INDEXES) {
			statement.execute(ddl);
		}
		installTrigger(connection, statement);
		// Old rows retain their saved_at order, with a deterministic tie breaker.
		// Positive sequence values are reserved for writes after trigger installation.
		statement.executeUpdate("""
				MERGE INTO GRAPH_CHECKPOINT c
				USING (
				    SELECT checkpoint_id, -ROW_NUMBER() OVER (ORDER BY saved_at DESC NULLS LAST, checkpoint_id DESC) seq
				    FROM GRAPH_CHECKPOINT WHERE checkpoint_seq IS NULL
				) old ON (c.checkpoint_id = old.checkpoint_id)
				WHEN MATCHED THEN UPDATE SET c.checkpoint_seq = old.seq
				""");
		try (var rows = statement.executeQuery("""
				SELECT nullable FROM user_tab_columns
				WHERE table_name = 'GRAPH_CHECKPOINT' AND column_name = 'CHECKPOINT_SEQ'
				""")) {
			rows.next();
			if ("Y".equals(rows.getString(1))) {
				statement.execute("ALTER TABLE GRAPH_CHECKPOINT MODIFY (checkpoint_seq NOT NULL)");
			}
		}
		if (!connection.getAutoCommit()) {
			connection.commit();
		}
	}

	private static void installTrigger(Connection connection, Statement statement) throws SQLException {
		if (!exists(connection, "SELECT 1 FROM user_triggers WHERE trigger_name = ?", REVISION_TRIGGER)) {
			statement.execute("""
					CREATE TRIGGER GRAPH_CHECKPOINT_GUARD_WRITE BEFORE INSERT OR UPDATE OF state_data ON GRAPH_CHECKPOINT
					FOR EACH ROW
					DECLARE
					    managed_only BOOLEAN;
					BEGIN
					    LOCK TABLE GRAPH_CHECKPOINT_GUARD IN ROW SHARE MODE;
					    SELECT g.managed_only INTO managed_only FROM GRAPH_CHECKPOINT_GUARD g WHERE singleton = 1;
					    IF managed_only AND NOT JSON_EXISTS(:NEW.state_data, '$.managedCheckpoint?(@ == true)') THEN
					        RAISE_APPLICATION_ERROR(-20001, 'Oracle checkpoint requires a managed writer');
					    END IF;
					    IF INSERTING THEN
					        :NEW.checkpoint_seq := GRAPH_CHECKPOINT_ORDER.NEXTVAL;
					    ELSE
					        :NEW.checkpoint_revision := :OLD.checkpoint_revision + 1;
					    END IF;
					END;
					""");
		}
		try (var errors = connection.prepareStatement("SELECT text FROM user_errors WHERE name = ? ORDER BY sequence")) {
			errors.setString(1, REVISION_TRIGGER);
			try (var rows = errors.executeQuery()) {
				if (rows.next()) {
					throw new SQLException("Cannot compile Oracle checkpoint writer trigger: " + rows.getString(1));
				}
			}
		}
	}

	private static void addColumn(Connection connection, Statement statement, String table, String column, String type)
			throws SQLException {
		try (var check = connection.prepareStatement("""
				SELECT 1 FROM user_tab_columns WHERE table_name = ? AND column_name = ?
				""")) {
			check.setString(1, table);
			check.setString(2, column);
			try (var rows = check.executeQuery()) {
				if (!rows.next()) {
					statement.execute("ALTER TABLE " + table + " ADD (" + column + " " + type + ")");
				}
			}
		}
	}

	private static boolean exists(Connection connection, String sql, String name) throws SQLException {
		try (var statement = connection.prepareStatement(sql)) {
			statement.setString(1, name);
			try (var rows = statement.executeQuery()) {
				return rows.next();
			}
		}
	}

	static void drop(Statement statement) throws SQLException {
		statement.execute("DROP TRIGGER IF EXISTS " + REVISION_TRIGGER);
		for (String table : List.of("GRAPH_CHECKPOINT_BLOB_PIN", "GRAPH_CHECKPOINT_BLOB_REF", "GRAPH_CHECKPOINT_CHILD_REF",
				"GRAPH_CHECKPOINT_BLOB_LEASE", "GRAPH_CHECKPOINT_BLOB", "GRAPH_CHECKPOINT_THREAD_LOCK",
				"GRAPH_CHECKPOINT_GC_ENABLED", "GRAPH_CHECKPOINT_GUARD")) {
			statement.execute("DROP TABLE IF EXISTS " + table);
		}
		statement.execute("DROP SEQUENCE IF EXISTS GRAPH_CHECKPOINT_ORDER");
	}

}
