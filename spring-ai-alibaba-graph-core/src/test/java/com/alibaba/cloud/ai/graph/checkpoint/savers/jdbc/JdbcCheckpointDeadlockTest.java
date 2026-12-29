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

import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class JdbcCheckpointDeadlockTest {

	private final JdbcManagedCheckpointSaver saver = mock(JdbcManagedCheckpointSaver.class);

	private final JdbcCheckpointStorage storage = new JdbcCheckpointStorage(saver, null);

	@Test
	void retriesRetainedCheckpointCleanupInANewTransaction() throws Exception {
		var first = mock(Connection.class);
		var second = mock(Connection.class);
		var failedBatch = mock(PreparedStatement.class);
		var retryBatch = mock(PreparedStatement.class);
		when(saver.dialect()).thenReturn(JdbcCheckpointDialect.MYSQL);
		when(saver.openLeaseConnection()).thenReturn(first, second);
		when(first.prepareStatement(anyString())).thenReturn(failedBatch);
		when(second.prepareStatement(anyString())).thenReturn(retryBatch);
		var failure = new SQLException("Batch failed");
		failure.setNextException(new SQLException("Deadlock", "40001", 1213));
		when(failedBatch.executeBatch()).thenThrow(failure);

		storage.deleteRetained("thread", List.of("old"));

		verify(first).rollback();
		verify(first, never()).commit();
		verify(first).close();
		verify(retryBatch).setString(1, "thread");
		verify(retryBatch).setString(2, "old");
		verify(retryBatch).executeBatch();
		verify(second).commit();
		verify(second).close();
	}

	@Test
	void stopsAfterFiveMysqlDeadlocks() throws Exception {
		assertAttempts(JdbcCheckpointDialect.MYSQL, new SQLException("Deadlock", "40001", 1213), 5);
	}

	@Test
	void doesNotRetryOtherMysqlFailures() throws Exception {
		assertAttempts(JdbcCheckpointDialect.MYSQL, new SQLException("Duplicate key", "23000", 1062), 1);
	}

	@Test
	void doesNotRetryOracleTransactions() throws Exception {
		assertAttempts(JdbcCheckpointDialect.ORACLE, new SQLException("Serialization failure", "40001"), 1);
	}

	private void assertAttempts(JdbcCheckpointDialect dialect, SQLException failure, int attempts) throws Exception {
		when(saver.dialect()).thenReturn(dialect);
		when(saver.openLeaseConnection()).thenThrow(failure);
		assertSame(failure, assertThrows(SQLException.class, () -> storage.deleteRetained("thread", List.of("old"))));
		verify(saver, times(attempts)).openLeaseConnection();
	}

}
