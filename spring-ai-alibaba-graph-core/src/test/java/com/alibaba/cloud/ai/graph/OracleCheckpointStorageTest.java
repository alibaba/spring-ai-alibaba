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
package com.alibaba.cloud.ai.graph;

import com.alibaba.cloud.ai.graph.checkpoint.savers.oracle.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.oracle.OracleCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.oracle.OracleSaver;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;

import javax.sql.DataSource;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import oracle.jdbc.OracleType;
import oracle.jdbc.datasource.impl.OracleDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.oracle.OracleContainer;

@EnabledIfDockerAvailable
@EnabledIf(value = "isCI", disabledReason = "Requires an Oracle Database server")
class OracleCheckpointStorageTest extends JdbcManagedCheckpointContract {

	private static OracleContainer oracle;
	private static OracleDataSource source;

	private static boolean isCI() {
		return "true".equalsIgnoreCase(System.getProperty("CI", System.getenv("CI")));
	}

	@BeforeAll
	static void startOracle() throws SQLException {
		String url = System.getenv("ORACLE_JDBC_URL");
		source = new OracleDataSource();
		if (url == null) {
			oracle = new OracleContainer("gvenzl/oracle-free:23.7-slim-faststart").withDatabaseName("pdb1")
				.withUsername("testuser").withPassword("testpwd").withStartupTimeout(Duration.ofSeconds(240));
			oracle.start();
			source.setURL(oracle.getJdbcUrl());
			source.setUser(oracle.getUsername());
			source.setPassword(oracle.getPassword());
		}
		else {
			source.setURL(url);
			source.setUser(System.getenv("ORACLE_JDBC_USER"));
			source.setPassword(System.getenv("ORACLE_JDBC_PASSWORD"));
		}
	}

	@AfterAll
	static void stopOracle() {
		if (oracle != null) {
			oracle.close();
		}
	}

	@Override
	protected DataSource source() {
		return source;
	}

	@Override
	protected OracleSaver saver(DataSource dataSource, Boolean managed, Schema schema) {
		var create = switch (schema) {
			case EXISTING -> CreateOption.CREATE_NONE;
			case INITIALIZE -> CreateOption.CREATE_IF_NOT_EXISTS;
			case REPLACE -> CreateOption.CREATE_OR_REPLACE;
		};
		var builder = OracleSaver.builder().dataSource(dataSource).createOption(create);
		return (managed == null ? builder : builder.managedCheckpoints(managed)).build();
	}

	@Override
	protected OracleCheckpointBlobStore store(DataSource source, SimpleMeterRegistry meters) {
		return new OracleCheckpointBlobStore(source, "test", meters, Duration.ofMinutes(5));
	}

	@Override
	protected String databaseClock() {
		return "SYSTIMESTAMP";
	}

	@Override
	protected String legacyInsertSql() {
		return """
				INSERT INTO GRAPH_CHECKPOINT(checkpoint_id, thread_id, node_id, next_node_id, state_data, state_content_type)
				VALUES (?, ?, 'prepare', 'finish', ?, ?)
				""";
	}

	@Override
	protected void bindLegacyCheckpointState(PreparedStatement insert, String json) throws SQLException {
		insert.setObject(3, json, OracleType.JSON);
		insert.setString(4, StateGraph.DEFAULT_JACKSON_SERIALIZER.contentType());
	}

	@Override
	protected void installForkFailure() throws SQLException {
		sql("""
				CREATE TRIGGER test_fail_managed_fork BEFORE INSERT ON GRAPH_CHECKPOINT FOR EACH ROW
				DECLARE
				    destination VARCHAR2(255);
				BEGIN
				    SELECT thread_name INTO destination FROM GRAPH_THREAD WHERE thread_id = :NEW.thread_id;
				    IF destination = 'parent' THEN
				        RAISE_APPLICATION_ERROR(-20002, 'test parent fork write failure');
				    END IF;
				END;
				""");
	}

	@Override
	protected void dropForkFailure() throws SQLException {
		sql("DROP TRIGGER test_fail_managed_fork");
	}

}
