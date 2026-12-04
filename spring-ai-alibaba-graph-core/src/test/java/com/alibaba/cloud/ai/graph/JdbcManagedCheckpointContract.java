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

import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.ChildCheckpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.PublishedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.jdbc.JdbcCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.jdbc.JdbcManagedCheckpointSaver;
import com.alibaba.cloud.ai.graph.state.RemoveMessage;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

abstract class JdbcManagedCheckpointContract {

	private static final Duration TIMEOUT = Duration.ofSeconds(30);
	private static final String LARGE = "large";

	protected enum Schema {
		EXISTING, INITIALIZE, REPLACE
	}

	protected abstract DataSource source();

	protected abstract JdbcManagedCheckpointSaver saver(DataSource source, Boolean managed, Schema schema);

	protected abstract JdbcCheckpointBlobStore store(DataSource source, SimpleMeterRegistry meters);

	protected abstract String legacyInsertSql();

	protected abstract String databaseClock();

	protected abstract void bindLegacyCheckpointState(PreparedStatement insert, String json) throws SQLException;

	protected abstract void installForkFailure() throws SQLException;

	protected abstract void dropForkFailure() throws SQLException;

	@BeforeEach
	void resetSchema() {
		saver(source(), false, Schema.REPLACE);
		saver(source(), true, Schema.INITIALIZE);
	}

	@Test
	void newTablesDefaultToManagedAndReopenedSaversUseTheSameMarker() {
		var fresh = saver(source(), null, Schema.REPLACE);
		assertTrue(fresh.managedCheckpointsEnabled());
		assertTrue(saver(source(), null, Schema.EXISTING).managedCheckpointsEnabled());
		assertFalse(store(new SimpleMeterRegistry()).collectGarbage(Duration.ZERO, 10).deletionEnabled());
	}

	@Test
	void releasedBinaryReadsBridgeWritesAndIsFencedAfterCutover() throws Exception {
		try (var published = new PublishedCheckpointSaver()) {
			var source = source();
			var bridge = saver(source, false, Schema.EXISTING);
			assertFalse(bridge.managedCheckpointsEnabled());
			String saverType = bridge.getClass().getName().split("checkpoint[.]savers[.]")[1];
			String saverPackage = saverType.substring(0, saverType.indexOf('.'));
			var builder = published.builder(saverType);
			published.configure(builder, "dataSource", DataSource.class, source);
			published.configure(builder, "maxCachedThreads", int.class, 0);
			published.createOption(builder, saverPackage, "CREATE_NONE");

			var old = published.build(builder);
			var run = thread("released-bridge");
			published.write(old, "released-bridge", Map.of("marker", "old"));
			assertEquals("old", bridge.get(run).orElseThrow().getState().get("marker"));
			bridge.put(run, Checkpoint.builder().nodeId("prepare").nextNodeId("finish")
					.state(Map.of("marker", "bridge progress")).build());
			var rolledBack = published.build(builder);
			assertEquals("bridge progress", published.read(rolledBack, "released-bridge", "marker"));
			published.write(rolledBack, "released-bridge", Map.of("marker", "last bare state"));

			bridge.activateManagedCheckpointWrites();
			assertThrows(IllegalStateException.class, () -> bridge.release(run));
			assertThrows(Exception.class, () -> published.write(old, "released-bridge", Map.of("marker", "late")));
			var managed = saver(source, false, Schema.EXISTING);
			assertTrue(managed.managedCheckpointsEnabled());
			assertEquals("last bare state", managed.get(run).orElseThrow().getState().get("marker"));
			managed.put(run, Checkpoint.builder().nodeId("prepare").nextNodeId("finish")
					.state(Map.of("marker", "managed")).build());
			assertEquals("managed", managed.get(run).orElseThrow().getState().get("marker"));
		}
	}

	@Test
	void readsPublishedBareStateAndFencesOldWritersOnlyAtCutover() throws Exception {
		var legacy = saver(source(), false, Schema.EXISTING);
		var thread = thread("legacy");
		var originalId = UUID.randomUUID().toString();
		var bare = StateGraph.DEFAULT_JACKSON_SERIALIZER.dataToBytes(Map.of(LARGE, "legacy", "read", true,
				"__spring_ai_alibaba_checkpoint_format__", "checkpoint-v1"));
		var threadRow = UUID.randomUUID().toString();
		try (var connection = source().getConnection(); var insertThread = connection.prepareStatement(
				"INSERT INTO GRAPH_THREAD(thread_id, thread_name) VALUES (?, ?)");
				var insert = connection.prepareStatement(legacyInsertSql())) {
			insertThread.setString(1, threadRow);
			insertThread.setString(2, thread.threadId().orElseThrow());
			insertThread.executeUpdate();
			insert.setString(1, originalId);
			insert.setString(2, threadRow);
			bindLegacyCheckpointState(insert, "{\"binaryPayload\":\"" + Base64.getEncoder().encodeToString(bare) + "\"}");
			insert.executeUpdate();
		}

		var store = store(new SimpleMeterRegistry());
		assertThrows(IllegalStateException.class, () -> store.setDeletionEnabled(true));
		legacy.put(thread("before-cutover"), Checkpoint.builder().nodeId("prepare").nextNodeId("finish").state(Map.of()).build());
		var saver = saver();
		saver.activateManagedCheckpointWrites();
		assertThrows(Exception.class,
				() -> legacy.put(thread("stale-writer"), Checkpoint.builder().nodeId("prepare").nextNodeId("finish").state(Map.of()).build()));

		var graph = graph().compile(config(saver, store));
		var output = graph.stream(Map.of(), thread.withResume()).blockLast(TIMEOUT).state();
		assertEquals("legacy", output.value("observed").orElseThrow());
		var old = saver.get(thread.withCheckPointId(originalId)).orElseThrow();
		assertEquals("checkpoint-v1", old.getState().get("__spring_ai_alibaba_checkpoint_format__"));
		assertFalse(old.hasExternalFormat());
		var latest = saver.get(thread).orElseThrow();
		assertEquals("checkpoint-v1", latest.stateForStorage().get("__spring_ai_alibaba_checkpoint_format__"));
		assertTrue(latest.hasExternalFormat());
	}

	@Test
	void additiveMigrationKeepsLegacyOrderAndAllowsPagedHistoryAfterNewWrites() throws Exception {
		var source = source();
		var legacy = saver(source, false, Schema.REPLACE);
		var run = thread("legacy-order");
		String first = "00000000-0000-0000-0000-000000000001";
		String second = "00000000-0000-0000-0000-000000000002";
		legacy.put(run, Checkpoint.builder().id(first).nodeId("prepare").nextNodeId("finish")
			.state(Map.of("marker", "older")).build());
		legacy.put(run, Checkpoint.builder().id(second).nodeId("prepare").nextNodeId("finish")
			.state(Map.of("marker", "newer")).build());
		updateTimestamp("UPDATE GRAPH_CHECKPOINT SET saved_at = ?", Instant.parse("2025-01-01T12:00:00Z"));

		saver(source, true, Schema.INITIALIZE).activateManagedCheckpointWrites();
		var managed = saver(source, true, Schema.INITIALIZE);
		var storage = managed.checkpointStorage(null);
		assertEquals(second, storage.readLatest(run).orElseThrow().getId());
		var third = Checkpoint.builder().nodeId("prepare").nextNodeId("finish").state(Map.of("marker", "new")).build();
		storage.commit(new CheckpointStorage.Write(run, third, Map.of(), 0), null);
		var page = storage.readHistoryPage(run, null, 1);
		assertEquals(third.getId(), page.checkpoints().get(0).getId());
		var next = storage.readHistoryPage(run, page.nextBeforeSequence(), 1);
		assertEquals(second, next.checkpoints().get(0).getId());
		assertEquals(first, storage.readHistoryPage(run, next.nextBeforeSequence(), 1).checkpoints().get(0).getId());
	}

	@Test
	void tenMegabyteColdRestoreKeepsBodyReadsAtZeroUntilTheValueIsAccessed() throws Exception {
		var payload = new byte[10 * 1024 * 1024];
		payload[0] = 23;
		payload[payload.length - 1] = 42;
		var thread = thread("cold");
		graph().compile(config(saver(), store(new SimpleMeterRegistry()), "finish"))
			.stream(Map.of(LARGE, payload), thread).blockLast(TIMEOUT);

		var meters = new SimpleMeterRegistry();
		var cold = graph().compile(config(saver(), store(meters), "finish"));
		var output = cold.stream(Map.of(), thread.withResume()).blockLast(TIMEOUT).state();
		assertTrue(output.<Boolean>value("done").orElseThrow());
		assertTrue(output.data().keySet().contains(LARGE));
		assertFalse(cold.getStateHistory(thread).isEmpty());
		assertEquals(0, meters.find("spring.ai.alibaba.checkpoint.blob.read").timers().size());
		var reads = meters.summary("spring.ai.alibaba.checkpoint.resume.blob.reads");
		assertEquals(1, reads.count());
		assertEquals(0, reads.totalAmount());
		assertEquals(0, meters.summary("spring.ai.alibaba.checkpoint.resume.blob.bytes").totalAmount());

		assertArrayEquals(payload, cold.getState(thread).state().value(LARGE, byte[].class).orElseThrow());
		assertEquals(1, meters.timer("spring.ai.alibaba.checkpoint.blob.read", "result", "success").count());
		assertEquals(payload.length, meters.counter("spring.ai.alibaba.checkpoint.blob.read.bytes").count());
	}

	@Test
	void competingInstancesFenceResumeAndLeaveAnUnselectedExternalVersionUnchanged() throws Exception {
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var executions = new AtomicInteger();
		var graph = new StateGraph().addNode("finish", (state, run) -> {
			executions.incrementAndGet();
			entered.countDown();
			return CompletableFuture.supplyAsync(() -> {
				try {
					if (!release.await(10, TimeUnit.SECONDS)) {
						throw new IllegalStateException("Timed out waiting for the concurrent resume");
					}
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
					throw new IllegalStateException(ex);
				}
				return Map.of("done", true);
			});
		}).addEdge(START, "finish").addEdge("finish", END);
		var thread = thread("concurrent");
		graph.compile(config(saver(), store(new SimpleMeterRegistry()), "finish"))
			.stream(Map.of(LARGE, "original"), thread).blockLast(TIMEOUT);
		var before = saver().get(thread).orElseThrow().externalValues().get(LARGE);
		var meters = new SimpleMeterRegistry();
		// This instance keeps its store binding, but removes the Key from its write selection.
		var a = graph.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver()).build())
			.checkpointBlobStore(store(meters)).interruptBefore("finish").build());
		var b = graph.compile(config(saver(), store(new SimpleMeterRegistry()), "finish"));
		var winner = a.stream(Map.of(), thread.withResume()).last().toFuture();
		try {
			assertTrue(entered.await(10, TimeUnit.SECONDS));
			assertThrows(Exception.class, () -> b.stream(Map.of(), thread.withResume()).blockLast(TIMEOUT));
		}
		finally {
			release.countDown();
		}
		assertTrue(winner.get(10, TimeUnit.SECONDS).state().<Boolean>value("done").orElseThrow());
		assertEquals(1, executions.get());
		assertEquals(0, meters.find("spring.ai.alibaba.checkpoint.blob.read").timers().size());
		assertEquals(before, saver().get(thread).orElseThrow().externalValues().get(LARGE));
	}

	@Test
	void failedGraphForkRollsBackChildrenBodiesAndReferences() throws Exception {
		var saver = saver();
		var store = store(new SimpleMeterRegistry());
		var config = config(saver, store);
		var child = graph().compile(CompileConfig.builder(config).interruptBefore("finish").build());
		var parent = new StateGraph().addNode("child", child).addEdge(START, "child").addEdge("child", END).compile(config);
		var thread = thread("parent");
		assertInstanceOf(InterruptionMetadata.class,
				parent.stream(Map.of(LARGE, "original"), thread).blockLast(TIMEOUT));
		var original = parent.getState(thread).config();
		var before = counts();
		installForkFailure();
		try {
			var failure = assertThrows(SQLException.class, () -> parent.forkState(original, Map.of(LARGE, "failed"), null));
			assertTrue(failure.getMessage().contains("test parent fork write failure"));
			assertEquals(before, counts());
		}
		finally {
			dropForkFailure();
		}
		var fork = parent.forkState(original, Map.of(LARGE, "replacement"), null);
		assertEquals("replacement", parent.getState(fork).state().value(LARGE).orElseThrow());
		assertEquals("original", parent.getState(original).state().value(LARGE).orElseThrow());
	}

	@Test
	void gcWaitsForPinsAndArchivesAndKeepsTheExactChildBoundToHistory() throws Exception {
		var saver = saver();
		var store = store(new SimpleMeterRegistry());
		var config = config(saver, store);
		var child = graph().compile(CompileConfig.builder(config).interruptBefore("finish").build());
		var parent = new StateGraph().addNode("child", child).addEdge(START, "child").addEdge("child", END).compile(config);
		var thread = thread("archive");
		assertInstanceOf(InterruptionMetadata.class,
				parent.stream(Map.of(LARGE, "older", "read", true), thread).blockLast(TIMEOUT));
		var historical = parent.getState(thread).config();
		var childRef = ChildCheckpoint.decode(saver.get(historical).orElseThrow().runtimeData().get(ChildCheckpoint.KEY))
			.orElseThrow();
		assertEquals("older", parent.stream(Map.of(), thread.withResume()).blockLast(TIMEOUT).state()
			.value("observed").orElseThrow());
		assertInstanceOf(InterruptionMetadata.class,
				parent.stream(Map.of(LARGE, "newer", "read", true), thread).blockLast(TIMEOUT));
		var pinned = parent.getState(historical).state();
		var childArchive = saver.release(childRef.select(thread));
		assertTrue(childArchive.checkpoints().stream().anyMatch(cp -> cp.getId().equals(childRef.checkpointId())));
		ageArchives();
		saver.activateManagedCheckpointWrites();
		assertFalse(store.collectGarbage(Duration.ZERO, 100).deletionEnabled());
		assertEquals(0, saver.pruneArchivedThreads(Duration.ofDays(1), 10));
		store.setDeletionEnabled(true);
		assertEquals(0, collectTwice(store));
		var branch = parent.forkState(historical, Map.of(), null);
		assertEquals("older", parent.stream(Map.of(), branch.withResume()).blockLast(TIMEOUT).state()
			.value("observed").orElseThrow());

		saver.release(thread);
		ageArchives();
		assertTrue(saver.pruneArchivedThreads(Duration.ofDays(1), 10) > 0);
		assertEquals(0, collectTwice(store));
		assertEquals("older", pinned.value(LARGE).orElseThrow());
	}

	@Test
	void gcMarksOnlyUnreferencedBodiesAndHonorsExplicitActivationAndGrace() throws Exception {
		var saver = saver();
		var store = store(new SimpleMeterRegistry());
		var thread = thread("garbage");
		var initial = graph().compile(config(saver, store, "finish"));
		initial.stream(Map.of(LARGE, "body"), thread).blockLast(TIMEOUT);
		saver.release(thread);
		var orphan = "orphan";
		store.putIfAbsent(orphan, new byte[] { 1, 2, 3 });

		var observed = store.collectGarbage(Duration.ZERO, 100);
		assertFalse(observed.deletionEnabled());
		assertEquals(1, observed.candidates());
		assertEquals(3, observed.candidateBytes());
		saver.activateManagedCheckpointWrites();
		store.setDeletionEnabled(true);
		assertEquals(0, store.collectGarbage(Duration.ofDays(1), 100).deleted());
		assertEquals(0, store.collectGarbage(Duration.ofDays(1), 100).deleted());
		assertEquals(1, store.collectGarbage(Duration.ZERO, 100).deleted());
		assertThrows(IllegalStateException.class, () -> store.get(orphan));

		ageArchives();
		assertEquals(1, saver.pruneArchivedThreads(Duration.ofDays(1), 10));
		assertEquals(0, collectTwice(store)); // In-flight snapshots still pin the original body.
		sql("UPDATE GRAPH_CHECKPOINT_BLOB_LEASE SET expires_at = " + databaseClock());
		assertEquals(1, collectTwice(store));
		assertEquals(0, count("GRAPH_CHECKPOINT_BLOB"));
	}

	@Test
	void gcCannotDeleteAVersionBeingPublishedByAnotherSaver() throws Exception {
		var bodies = store(new SimpleMeterRegistry());
		var collector = store(new SimpleMeterRegistry());
		var run = thread("gc-race");
		var version = "version-in-publication";
		var bytes = new byte[] { 4, 2 };
		saver().activateManagedCheckpointWrites();
		bodies.putIfAbsent(version, bytes);
		collector.setDeletionEnabled(true);
		assertEquals(0, collector.collectGarbage(Duration.ZERO, 100).deleted());

		var publishing = new CountDownLatch(1);
		var continueWrite = new CountDownLatch(1);
		DataSource writerSource = blockInsert(source(), publishing, continueWrite);
		var storage = saver(writerSource, true, Schema.EXISTING)
			.checkpointStorage(store(writerSource, new SimpleMeterRegistry()));
		var checkpoint = Checkpoint.builder().nodeId("prepare").nextNodeId("finish").state(Map.of()).build()
			.withStoredState(Map.of(), Map.of(),
					Map.of(LARGE, Map.of("namespace", bodies.namespace(), "version", version, "codec", "bytes-v1")), true);
		var publisher = CompletableFuture.runAsync(() -> {
			try {
				storage.commit(new CheckpointStorage.Write(run, checkpoint, Map.of(), 0), null);
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		});
		CompletableFuture<CheckpointStorage.GarbageCollector.Result> gc;
		try {
			assertTrue(publishing.await(10, TimeUnit.SECONDS));
			gc = CompletableFuture.supplyAsync(() -> collector.collectGarbage(Duration.ZERO, 100));
			var waitingCollector = gc;
			assertThrows(TimeoutException.class, () -> waitingCollector.get(200, TimeUnit.MILLISECONDS));
		}
		finally {
			continueWrite.countDown();
		}
		publisher.get(15, TimeUnit.SECONDS);
		assertEquals(0, gc.get(15, TimeUnit.SECONDS).deleted());
		assertEquals(0, collectTwice(collector));
		assertArrayEquals(bytes, bodies.get(version));
	}

	private static DataSource blockInsert(DataSource source, CountDownLatch publishing, CountDownLatch continueWrite) {
		return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] { DataSource.class },
				(dataSource, method, args) -> {
					Object result = invoke(source, method, args);
					if (result instanceof Connection connection) {
						return Proxy.newProxyInstance(Connection.class.getClassLoader(),
								new Class<?>[] { Connection.class }, (proxy, operation, parameters) -> {
									Object prepared = invoke(connection, operation, parameters);
									if (prepared instanceof PreparedStatement statement
											&& parameters[0] instanceof String sql
											&& sql.startsWith("INSERT INTO GRAPH_CHECKPOINT(")) {
										return Proxy.newProxyInstance(PreparedStatement.class.getClassLoader(),
												new Class<?>[] { PreparedStatement.class }, (p, called, supplied) -> {
													if (called.getName().equals("executeUpdate")) {
														publishing.countDown();
														if (!continueWrite.await(15, TimeUnit.SECONDS)) {
															throw new SQLException("Timed out waiting to publish checkpoint");
														}
													}
													return invoke(statement, called, supplied);
												});
									}
									return prepared;
								});
					}
					return result;
				});
	}

	private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
		try {
			return method.invoke(target, args);
		}
		catch (InvocationTargetException ex) {
			throw ex.getCause();
		}
	}

	@Test
	void staleRevisionCannotReplaceACheckpointAndItsManifest() throws Exception {
		var blobs = store(new SimpleMeterRegistry());
		var writer = saver().checkpointStorage(blobs);
		var other = saver().checkpointStorage(blobs);
		var run = thread("revision");
		var initial = Checkpoint.builder().nodeId("prepare").nextNodeId("finish").state(Map.of("version", 0)).build();
		var selected = writer.commit(new CheckpointStorage.Write(run, initial, Map.of(), 0), null);
		var stale = other.readCheckpoint(selected, null).orElseThrow();
		var fresh = writer.readCheckpoint(selected, null).orElseThrow()
			.withStoredState(Map.of("version", 1), Map.of(), Map.of(), false);
		writer.commit(new CheckpointStorage.Write(selected, fresh, Map.of(), 0), null);

		var failed = stale.withStoredState(Map.of("version", 2), Map.of(),
				Map.of(LARGE, Map.of("namespace", "test", "version", "unused", "codec", "bytes-v1")), true);
		assertThrows(IllegalStateException.class, () -> other.commit(
				new CheckpointStorage.Write(selected, failed, Map.of("unused", new byte[] { 2 }), 1), null));
		assertEquals(1, writer.readCheckpoint(selected, null).orElseThrow().getState().get("version"));
		assertEquals(0, count("GRAPH_CHECKPOINT_BLOB_REF"));
		assertEquals(0, count("GRAPH_CHECKPOINT_BLOB"));
	}

	@Test
	void defaultParallelModeDoesNotRerunCompletedTasksInAFork() throws Exception {
		var prepared = new AtomicInteger();
		var sibling = new AtomicInteger();
		var graph = new StateGraph(() -> Map.of("results", new AppendStrategy()))
			.addNode("prepare", (state, run) -> {
				prepared.incrementAndGet();
				return completedFuture(Map.of("prepared", true));
			})
			.addNode("pause", (state, run) -> state.value("paused").isEmpty()
				? completedFuture(new NodePause(InterruptionMetadata.builder("pause", state).interruptionId("approval")
					.build()).withUpdates(Map.of("paused", true)))
				: completedFuture(Map.of("results", "resumed")))
			.addNode("sibling", (state, run) -> {
				sibling.incrementAndGet();
				return completedFuture(Map.of("results", "sibling"));
			})
			.addNode("join", (state, run) -> completedFuture(Map.of()))
			.addEdge(START, "prepare").addEdge(START, "sibling").addEdge("prepare", "pause")
			.addEdge("pause", "join").addEdge("sibling", "join").addEdge("join", END);

		var original = thread("parallel");
		var initial = graph.compile(deltaConfig());
		var pause = assertInstanceOf(InterruptionMetadata.class,
				initial.stream(Map.of("results", List.of("base")), original).blockLast(TIMEOUT));
		var history = initial.getState(original).config();
		var cold = graph.compile(deltaConfig());
		var branch = cold.forkState(history, Map.of(), null);
		var resumed = cold.stream(Map.of(), RunnableConfig.builder(branch).addHumanFeedback(pause).build())
			.blockLast(TIMEOUT).state();
		assertEquals(List.of("base", "resumed", "sibling"), resumed.value("results").orElseThrow());
		assertEquals(1, prepared.get());
		assertEquals(1, sibling.get());
		var reader = graph.compile(config(saver(), store(new SimpleMeterRegistry())));
		var head = RunnableConfig.builder(branch).checkPointId(null).build();
		assertEquals(List.of("base", "resumed", "sibling"), reader.getState(head).state().value("results").orElseThrow());
		assertEquals(List.of("base"), reader.getState(history).state().value("results").orElseThrow());
	}

	@Test
	void turnsOffDeltaWritesWithoutLosingHistoricalMessagesOrReplayingRemovedIds() throws Exception {
		var graph = new StateGraph(() -> Map.of("results", new MessageIdStrategy()))
			.addNode("append", (state, run) -> completedFuture(Map.of("results", message("first", "updated"))))
			.addNode("remove", (state, run) -> completedFuture(Map.of("results", new RemoveMessage("second"))))
			.addEdge(START, "append").addEdge("append", "remove").addEdge("remove", END);
		var run = thread("delta");
		var writer = graph.compile(deltaConfig());
		writer.stream(Map.of("results", List.of(message("first", "original"), message("second", "remove me"))), run)
			.blockLast(TIMEOUT);
		var stored = saver().get(run).orElseThrow();
		assertTrue(stored.externalValues().get("results").containsKey("deltaParts"));
		var reader = graph.compile(config(saver(), store(new SimpleMeterRegistry())));
		List<Message> restored = reader.getState(run).state().<List<Message>>value("results").orElseThrow();
		assertEquals(List.of("updated"), restored.stream().map(Message::getText).toList());
	}

	private static UserMessage message(String id, String text) {
		return UserMessage.builder().text(text).metadata(Map.of(MessageIdStrategy.MESSAGE_ID, id)).build();
	}

	private CompileConfig deltaConfig() {
		return CompileConfig.builder(config(saver(), store(new SimpleMeterRegistry())))
			.externalizeCheckpointKeys(LARGE, "results").checkpointDeltaKeys("results").taskCheckpoints(false).build();
	}

	private JdbcManagedCheckpointSaver saver() {
		var saver = saver(source(), true, Schema.EXISTING);
		if (saver.managedCheckpointsEnabled()) {
			return saver;
		}
		try {
			saver.activateManagedCheckpointWrites();
		}
		catch (SQLException ex) {
			throw new IllegalStateException(ex);
		}
		return saver(source(), true, Schema.EXISTING);
	}

	private JdbcCheckpointBlobStore store(SimpleMeterRegistry meters) {
		return store(source(), meters);
	}

	private static CompileConfig config(JdbcManagedCheckpointSaver saver, JdbcCheckpointBlobStore store,
			String... interrupts) {
		return CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build())
			.checkpointBlobStore(store).externalizeCheckpointKeys(LARGE).interruptBefore(interrupts).build();
	}

	private static RunnableConfig thread(String name) {
		return RunnableConfig.builder().threadId(name).build();
	}

	private static StateGraph graph() throws Exception {
		return new StateGraph(() -> Map.of(LARGE, new ReplaceStrategy(), "read", new ReplaceStrategy()))
			.addNode("prepare", (state, run) -> completedFuture(Map.of()))
			.addNode("finish", (state, run) -> completedFuture(state.<Boolean>value("read").orElse(false)
				? Map.of("observed", state.value(LARGE).orElseThrow()) : Map.of("done", true)))
			.addEdge(START, "prepare").addEdge("prepare", "finish").addEdge("finish", END);
	}

	private void ageArchives() throws SQLException {
		updateTimestamp("UPDATE GRAPH_THREAD SET archived_at = ? WHERE is_released = TRUE",
				Instant.now().minus(Duration.ofDays(2)));
	}

	private void updateTimestamp(String sql, Instant time) throws SQLException {
		try (var connection = source().getConnection(); var statement = connection.prepareStatement(sql)) {
			statement.setTimestamp(1, Timestamp.from(time));
			statement.executeUpdate();
		}
	}

	private List<Long> counts() throws SQLException {
		return List.of(count("GRAPH_THREAD"), count("GRAPH_CHECKPOINT"), count("GRAPH_CHECKPOINT_BLOB"),
				count("GRAPH_CHECKPOINT_BLOB_REF"), count("GRAPH_CHECKPOINT_CHILD_REF"));
	}

	private long count(String table) throws SQLException {
		try (var connection = source().getConnection(); var statement = connection.createStatement();
				var rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
			rows.next();
			return rows.getLong(1);
		}
	}

	protected final void sql(String sql) throws SQLException {
		try (var connection = source().getConnection(); var statement = connection.createStatement()) {
			statement.execute(sql);
		}
	}

	private static long collectTwice(JdbcCheckpointBlobStore store) {
		return store.collectGarbage(Duration.ZERO, 100).deleted() + store.collectGarbage(Duration.ZERO, 100).deleted();
	}

}
