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

import com.alibaba.cloud.ai.graph.checkpoint.savers.mysql.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.mysql.MysqlCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.mysql.MysqlSaver;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;

import javax.sql.DataSource;

import com.mysql.cj.jdbc.MysqlDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

@EnabledIfDockerAvailable
@EnabledIf(value = "isCI", disabledReason = "Requires a MySQL server")
class MysqlCheckpointStorageTest extends JdbcManagedCheckpointContract {

	private static MySQLContainer<?> mysql;
	private static MysqlDataSource source;

	private static boolean isCI() {
		return "true".equalsIgnoreCase(System.getProperty("CI", System.getenv("CI")));
	}

	@BeforeAll
	static void startMysql() throws SQLException {
		String url = System.getenv("MYSQL_JDBC_URL");
		source = new MysqlDataSource();
		source.setMaxAllowedPacket(64 * 1024 * 1024);
		if (url == null) {
			mysql = new MySQLContainer<>("mysql:8.0")
				.withCommand("--log-bin-trust-function-creators=1", "--max-allowed-packet=67108864");
			mysql.start();
			source.setURL(mysql.getJdbcUrl());
			source.setUser(mysql.getUsername());
			source.setPassword(mysql.getPassword());
		}
		else {
			source.setURL(url);
			source.setUser(System.getenv("MYSQL_JDBC_USER"));
			source.setPassword(System.getenv("MYSQL_JDBC_PASSWORD"));
		}
	}

	@AfterAll
	static void stopMysql() {
		if (mysql != null) {
			mysql.close();
		}
	}

	@Override
	protected DataSource source() {
		return source;
	}

	@Override
	protected MysqlSaver saver(DataSource dataSource, Boolean managed, Schema schema) {
		var create = switch (schema) {
			case EXISTING -> CreateOption.CREATE_NONE;
			case INITIALIZE -> CreateOption.CREATE_IF_NOT_EXISTS;
			case REPLACE -> CreateOption.CREATE_OR_REPLACE;
		};
		var builder = MysqlSaver.builder().dataSource(dataSource).createOption(create);
		return (managed == null ? builder : builder.managedCheckpoints(managed)).build();
	}

	@Override
	protected MysqlCheckpointBlobStore store(DataSource source, SimpleMeterRegistry meters) {
		return new MysqlCheckpointBlobStore(source, "test", meters, Duration.ofMinutes(5));
	}

	@Override
	protected String databaseClock() {
		return "UTC_TIMESTAMP(6)";
	}

	@Override
	protected String legacyInsertSql() {
		return """
				INSERT INTO GRAPH_CHECKPOINT(checkpoint_id, thread_id, node_id, next_node_id, state_data)
				VALUES (?, ?, 'prepare', 'finish', ?)
				""";
	}

	@Override
	protected void bindLegacyCheckpointState(PreparedStatement insert, String json) throws SQLException {
		insert.setString(3, json);
	}

	@Override
	protected void installForkFailure() throws SQLException {
		sql("""
				CREATE TRIGGER test_fail_managed_fork BEFORE INSERT ON GRAPH_CHECKPOINT FOR EACH ROW
				BEGIN
				    IF EXISTS (SELECT 1 FROM GRAPH_THREAD WHERE thread_id = NEW.thread_id AND thread_name = 'parent') THEN
				        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'test parent fork write failure';
				    END IF;
				END
				""");
	}

	@Override
	protected void dropForkFailure() throws SQLException {
		sql("DROP TRIGGER test_fail_managed_fork");
	}

}
