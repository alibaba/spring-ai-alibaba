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
package com.alibaba.cloud.ai.graph.checkpoint.savers;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.h2.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.h2.H2Saver;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver.CHECKPOINTS_NUM_RETAINED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class H2SaverTest {

	@Test
	void expiredExecutionLeaseCannotWriteAfterAnotherSaverTakesOver() throws Exception {
		var dataSource = dataSource();
		var first = saver(dataSource, CreateOption.CREATE_OR_REPLACE);
		var second = saver(dataSource, CreateOption.CREATE_IF_NOT_EXISTS);
		var run = config("h2-fenced-thread");
		try (var original = first.acquireExecutionLease(run)) {
			var initial = original.configure(run);
			first.put(initial, checkpoint("initial"));
			assertThrows(IllegalStateException.class, () -> second.acquireExecutionLease(run));
			try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
					UPDATE graph_execution_lease SET expires_at = DATEADD(SECOND, -1, CURRENT_TIMESTAMP)
					WHERE thread_name = ?
					""")) {
				statement.setString(1, run.threadId().orElseThrow());
				assertEquals(1, statement.executeUpdate());
			}
			try (var takeover = second.acquireExecutionLease(run)) {
				var newOwner = takeover.configure(run);
				second.put(newOwner, checkpoint("new owner"));
				assertThrows(IllegalStateException.class, () -> first.put(initial, checkpoint("stale")));
				assertThrows(IllegalStateException.class, () -> first.release(initial));
				original.close();
				second.put(newOwner, checkpoint("still active"));
			}
		}
		assertEquals("still active", first.get(run).orElseThrow().getState().get("value"));
		assertEquals(3, first.list(run).size());
	}

	@Test
	void shouldPersistAndReloadCheckpointsFromH2() throws Exception {
		DataSource dataSource = dataSource();
		var saver = saver(dataSource, CreateOption.CREATE_OR_REPLACE);
		String threadId = "h2-persist-thread";
		var firstCheckpoint = checkpoint("first");
		var secondCheckpoint = checkpoint("second");
		var thirdCheckpoint = checkpoint("third");

		saver.put(config(threadId), firstCheckpoint);
		saver.put(config(threadId), secondCheckpoint);
		saver.put(config(threadId), thirdCheckpoint);

		Collection<Checkpoint> history = saver.list(config(threadId));
		assertEquals(3, history.size());
		assertEquals(thirdCheckpoint.getId(), history.iterator().next().getId());
		assertEquals(firstCheckpoint.getId(), saver.get(config(threadId, firstCheckpoint.getId())).orElseThrow().getId());

		var reloadedSaver = saver(dataSource, CreateOption.CREATE_IF_NOT_EXISTS);
		assertEquals(thirdCheckpoint.getId(), reloadedSaver.get(config(threadId)).orElseThrow().getId());
	}

	@Test
	void shouldReadLatestCheckpointFromStorageByDefault() throws Exception {
		DataSource dataSource = dataSource();
		var firstSaver = saver(dataSource, CreateOption.CREATE_OR_REPLACE);
		var secondSaver = saver(dataSource, CreateOption.CREATE_IF_NOT_EXISTS);
		String threadId = "h2-default-storage-thread";
		var firstCheckpoint = checkpoint("first");
		var secondCheckpoint = checkpoint("second");

		firstSaver.put(config(threadId), firstCheckpoint);
		assertEquals(firstCheckpoint.getId(), firstSaver.get(config(threadId)).orElseThrow().getId());

		secondSaver.put(config(threadId), secondCheckpoint);

		assertEquals(secondCheckpoint.getId(), firstSaver.get(config(threadId)).orElseThrow().getId());
	}

	@Test
	void shouldReleaseThreadAndAllowNewActiveThreadWithSameName() throws Exception {
		DataSource dataSource = dataSource();
		var saver = saver(dataSource, CreateOption.CREATE_OR_REPLACE);
		String threadId = "h2-release-thread";
		var releasedCheckpoint = checkpoint("released");
		var newCheckpoint = checkpoint("new");

		saver.put(config(threadId), releasedCheckpoint);
		var released = saver.release(config(threadId));

		assertEquals(threadId, released.threadId());
		assertEquals(1, released.checkpoints().size());
		assertTrue(saver.get(config(threadId)).isEmpty());

		saver.put(config(threadId), newCheckpoint);

		assertEquals(newCheckpoint.getId(), saver.get(config(threadId)).orElseThrow().getId());
		assertEquals(1, saver.list(config(threadId)).size());
		assertEquals(2, rowCount(dataSource, "GRAPH_THREAD"));
	}

	@Test
	void shouldKeepOneActiveThreadWhenSaversShareDatasource() throws Exception {
		DataSource dataSource = dataSource();
		var firstSaver = saver(dataSource, CreateOption.CREATE_OR_REPLACE);
		var secondSaver = saver(dataSource, CreateOption.CREATE_IF_NOT_EXISTS);
		String threadId = "h2-shared-active-thread";
		var start = new CountDownLatch(1);
		var executor = Executors.newFixedThreadPool(2);
		try {
			var firstWrite = executor.submit(() -> {
				start.await(5, TimeUnit.SECONDS);
				firstSaver.put(config(threadId), checkpoint("first"));
				return null;
			});
			var secondWrite = executor.submit(() -> {
				start.await(5, TimeUnit.SECONDS);
				secondSaver.put(config(threadId), checkpoint("second"));
				return null;
			});

			start.countDown();
			firstWrite.get(5, TimeUnit.SECONDS);
			secondWrite.get(5, TimeUnit.SECONDS);
		}
		finally {
			executor.shutdownNow();
		}

		assertEquals(1, activeThreadCount(dataSource, threadId));
		assertEquals(2, firstSaver.list(config(threadId)).size());
	}

	@Test
	void shouldRetainOnlyConfiguredNumberOfCheckpoints() throws Exception {
		DataSource dataSource = dataSource();
		var saver = saver(dataSource, CreateOption.CREATE_OR_REPLACE);
		String threadId = "h2-retention-thread";
		var config = RunnableConfig.builder()
				.threadId(threadId)
				.checkpointsNumRetained(2)
				.build();
		var firstCheckpoint = checkpoint("first");
		var secondCheckpoint = checkpoint("second");
		var thirdCheckpoint = checkpoint("third");

		saver.put(config, firstCheckpoint);
		saver.put(config, secondCheckpoint);
		saver.put(config, thirdCheckpoint);

		Collection<Checkpoint> history = saver.list(config);
		assertEquals(2, history.size());
		assertEquals(thirdCheckpoint.getId(), history.iterator().next().getId());
		assertTrue(saver.get(config(threadId, firstCheckpoint.getId())).isEmpty());
		assertEquals(2, rowCount(dataSource, "GRAPH_CHECKPOINT"));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void shouldRejectInvalidRetentionBeforeWritingCheckpoint(boolean replace) throws Exception {
		var dataSource = dataSource();
		var writer = saver(dataSource, CreateOption.CREATE_OR_REPLACE);
		var config = config("invalid-retention");
		var original = checkpoint("original");
		writer.put(config, original);

		var invalid = RunnableConfig.builder(config)
				.addMetadata(CHECKPOINTS_NUM_RETAINED, "not-a-number");
		var change = Checkpoint.builder()
				.nodeId("agent_1")
				.nextNodeId(END)
				.state(Map.of("value", "unexpected"));
		if (replace) {
			invalid.checkPointId(original.getId());
			change.id(original.getId());
		}
		assertThrows(NumberFormatException.class, () -> writer.put(invalid.build(), change.build()));

		var reader = saver(dataSource, CreateOption.CREATE_IF_NOT_EXISTS);
		assertEquals(1, reader.list(config).size());
		var latest = reader.get(config).orElseThrow();
		assertEquals(original.getId(), latest.getId());
		assertEquals("original", latest.getState().get("value"));
	}

	@Test
	void shouldRejectNegativeMaxCachedThreads() {
		var builder = H2Saver.builder()
				.dataSource(dataSource())
				.stateSerializer(StateGraph.DEFAULT_JACKSON_SERIALIZER);

		var exception = org.junit.jupiter.api.Assertions.assertThrows(
				IllegalArgumentException.class,
				() -> builder.maxCachedThreads(-1));
		assertEquals("maxCachedThreads must be greater than or equal to 0", exception.getMessage());
	}

	private static H2Saver saver(DataSource dataSource, CreateOption createOption) {
		return H2Saver.builder()
				.dataSource(dataSource)
				.stateSerializer(StateGraph.DEFAULT_JACKSON_SERIALIZER)
				.createOption(createOption)
				.build();
	}

	private static DataSource dataSource() {
		var dataSource = new JdbcDataSource();
		dataSource.setURL("jdbc:h2:mem:h2_saver_" + UUID.randomUUID()
				+ ";DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE");
		dataSource.setUser("sa");
		dataSource.setPassword("");
		return dataSource;
	}

	private static RunnableConfig config(String threadId) {
		return RunnableConfig.builder().threadId(threadId).build();
	}

	private static RunnableConfig config(String threadId, String checkpointId) {
		return RunnableConfig.builder().threadId(threadId).checkPointId(checkpointId).build();
	}

	private static Checkpoint checkpoint(String value) {
		return Checkpoint.builder()
				.nodeId("agent_1")
				.nextNodeId(END)
				.state(Map.of("value", value))
				.build();
	}

	private static int rowCount(DataSource dataSource, String tableName) throws SQLException {
		try (Connection connection = dataSource.getConnection();
				PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + tableName);
				var resultSet = statement.executeQuery()) {
			resultSet.next();
			return resultSet.getInt(1);
		}
	}

	private static int activeThreadCount(DataSource dataSource, String threadId) throws SQLException {
		try (Connection connection = dataSource.getConnection();
				PreparedStatement statement = connection.prepareStatement("""
						SELECT COUNT(*)
						FROM GRAPH_THREAD
						WHERE thread_name = ? AND is_released = FALSE
						""")) {
			statement.setString(1, threadId);
			try (var resultSet = statement.executeQuery()) {
				resultSet.next();
				return resultSet.getInt(1);
			}
		}
	}

}
