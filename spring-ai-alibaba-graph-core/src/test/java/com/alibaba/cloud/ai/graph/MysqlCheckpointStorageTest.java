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
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.mysql.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.mysql.MysqlCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.mysql.MysqlSaver;
import com.alibaba.cloud.ai.graph.state.RemoveMessage;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import com.mysql.cj.jdbc.MysqlDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfDockerAvailable
@EnabledIf(value = "isCI", disabledReason = "Requires a MySQL server, provisioned using Testcontainers or the CI environment")
class MysqlCheckpointStorageTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(30);
	private static final String LARGE = "large";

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
			mysql = new MySQLContainer<>("mysql:8.0").withCommand("--log-bin-trust-function-creators=1", "--max-allowed-packet=67108864");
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

	@BeforeEach
	void resetSchema() {
		MysqlSaver.builder().dataSource(source).managedCheckpoints(true).createOption(CreateOption.CREATE_OR_REPLACE).build();
	}

	@Test
	void readsPublishedBareStateAndFencesOldWritersOnlyAtCutover() throws Exception {
		var legacy = MysqlSaver.builder().dataSource(source).createOption(CreateOption.CREATE_NONE).build();
		var thread = thread("legacy");
		var originalId = UUID.randomUUID().toString();
		var bare = StateGraph.DEFAULT_JACKSON_SERIALIZER.dataToBytes(Map.of(LARGE, "legacy", "read", true,
				"__spring_ai_alibaba_checkpoint_format__", "checkpoint-v1"));
		var archivedId = UUID.randomUUID().toString();
		try (var connection = source.getConnection(); var insertThread = connection.prepareStatement(
				"INSERT INTO GRAPH_THREAD(thread_id, thread_name) VALUES (?, ?)"); var insert = connection.prepareStatement("""
				INSERT INTO GRAPH_CHECKPOINT(checkpoint_id, thread_id, node_id, next_node_id, state_data)
				VALUES (?, ?, 'prepare', 'finish', JSON_OBJECT('binaryPayload', ?))
				""")) {
			insertThread.setString(1, archivedId);
			insertThread.setString(2, thread.threadId().orElseThrow());
			insertThread.executeUpdate();
			insert.setString(1, originalId);
			insert.setString(2, archivedId);
			insert.setString(3, Base64.getEncoder().encodeToString(bare));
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
		sql("""
				CREATE TRIGGER test_fail_mysql_fork BEFORE INSERT ON GRAPH_CHECKPOINT FOR EACH ROW
				BEGIN
				    IF EXISTS (SELECT 1 FROM GRAPH_THREAD WHERE thread_id = NEW.thread_id AND thread_name = 'parent') THEN
				        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'test parent fork write failure';
				    END IF;
				END
				""");
		try {
			var failure = assertThrows(SQLException.class, () -> parent.forkState(original, Map.of(LARGE, "failed"), null));
			assertTrue(failure.getMessage().contains("test parent fork write failure"));
			assertEquals(before, counts());
		}
		finally {
			sql("DROP TRIGGER test_fail_mysql_fork");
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
		sql("UPDATE GRAPH_CHECKPOINT_BLOB_LEASE SET expires_at = UTC_TIMESTAMP(6)");
		assertEquals(1, collectTwice(store));
		assertEquals(0, count("GRAPH_CHECKPOINT_BLOB"));
	}

	@Test
	void gcCannotDeleteAVersionBeingPublishedByAnotherSaver() throws Exception {
		var saver = saver();
		var bodies = store(new SimpleMeterRegistry());
		var collector = store(new SimpleMeterRegistry());
		var run = thread("gc-race");
		var version = "version-in-publication";
		var bytes = new byte[] { 4, 2 };
		saver.activateManagedCheckpointWrites();
		bodies.putIfAbsent(version, bytes);
		collector.setDeletionEnabled(true);
		assertEquals(0, collector.collectGarbage(Duration.ZERO, 100).deleted());

		var storage = saver.checkpointStorage(bodies);
		var checkpoint = Checkpoint.builder().nodeId("prepare").nextNodeId("finish").state(Map.of()).build()
			.withStoredState(Map.of(), Map.of(),
					Map.of(LARGE, Map.of("namespace", bodies.namespace(), "version", version, "codec", "bytes-v1")), true);
		sql("""
				CREATE TRIGGER test_hold_mysql_commit BEFORE INSERT ON GRAPH_CHECKPOINT FOR EACH ROW
				BEGIN
				    DO GET_LOCK('saa_gc_test_entered', 0);
				    DO GET_LOCK('saa_gc_test_release', 15);
				    DO RELEASE_LOCK('saa_gc_test_release');
				    DO RELEASE_LOCK('saa_gc_test_entered');
				END
				""");
		try (var blocker = source.getConnection(); var lock = blocker.createStatement()) {
			try (var rows = lock.executeQuery("SELECT GET_LOCK('saa_gc_test_release', 0)")) {
				assertTrue(rows.next());
				assertEquals(1, rows.getInt(1));
			}
			var publisher = CompletableFuture.runAsync(() -> {
				try {
					storage.commit(new CheckpointStorage.Write(run, checkpoint, Map.of(), 0), null);
				}
				catch (Exception ex) {
					throw new IllegalStateException(ex);
				}
			});
			CompletableFuture<MysqlCheckpointBlobStore.GcResult> gc;
			try {
				awaitPublishingTrigger();
				gc = CompletableFuture.supplyAsync(() -> collector.collectGarbage(Duration.ZERO, 100));
				var waitingCollector = gc;
				assertThrows(TimeoutException.class, () -> waitingCollector.get(200, TimeUnit.MILLISECONDS));
			}
			finally {
				lock.execute("DO RELEASE_LOCK('saa_gc_test_release')");
			}
			publisher.get(15, TimeUnit.SECONDS);
			assertEquals(0, gc.get(15, TimeUnit.SECONDS).deleted());
			assertEquals(0, collectTwice(collector));
			assertArrayEquals(bytes, bodies.get(version));
		}
		finally {
			sql("DROP TRIGGER test_hold_mysql_commit");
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

	private static void awaitPublishingTrigger() throws Exception {
		long deadline = System.nanoTime() + TIMEOUT.toNanos();
		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			while (System.nanoTime() < deadline) {
				try (var rows = statement.executeQuery("SELECT IS_USED_LOCK('saa_gc_test_entered') IS NOT NULL")) {
					if (rows.next() && rows.getBoolean(1)) {
						return;
					}
				}
				Thread.sleep(10);
			}
		}
		throw new IllegalStateException("MySQL publish trigger did not acquire its lock");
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

	private static MysqlSaver saver() {
		return MysqlSaver.builder().dataSource(source).managedCheckpoints(true).createOption(CreateOption.CREATE_NONE).build();
	}

	private static MysqlCheckpointBlobStore store(SimpleMeterRegistry meters) {
		return new MysqlCheckpointBlobStore(source, "test", meters, Duration.ofMinutes(5));
	}

	private static CompileConfig config(MysqlSaver saver, MysqlCheckpointBlobStore store, String... interrupts) {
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

	private static void ageArchives() throws SQLException {
		sql("UPDATE GRAPH_THREAD SET archived_at = TIMESTAMPADD(DAY, -2, UTC_TIMESTAMP(6)) WHERE is_released");
	}

	private static List<Long> counts() throws SQLException {
		return List.of(count("GRAPH_THREAD"), count("GRAPH_CHECKPOINT"), count("GRAPH_CHECKPOINT_BLOB"),
				count("GRAPH_CHECKPOINT_BLOB_REF"), count("GRAPH_CHECKPOINT_CHILD_REF"));
	}

	private static long count(String table) throws SQLException {
		try (var connection = source.getConnection(); var statement = connection.createStatement();
				var rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
			rows.next();
			return rows.getLong(1);
		}
	}

	private static void sql(String sql) throws SQLException {
		try (var connection = source.getConnection(); var statement = connection.createStatement()) {
			statement.execute(sql);
		}
	}

	private static long collectTwice(MysqlCheckpointBlobStore store) {
		return store.collectGarbage(Duration.ZERO, 100).deleted() + store.collectGarbage(Duration.ZERO, 100).deleted();
	}

}
