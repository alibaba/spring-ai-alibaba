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
import com.alibaba.cloud.ai.graph.action.MultiCommand;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.action.Send;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.ChildCheckpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointDeltaReducer;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.PublishedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.ManagedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresCheckpointBlobStore;
import com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.alibaba.cloud.ai.graph.state.ReplaceAllWith;
import com.alibaba.cloud.ai.graph.state.RemoveMessage;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.ai.chat.messages.UserMessage;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncMultiCommandAction.node_async;
import static com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy.MESSAGE_ID;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers(disabledWithoutDocker = true)
class PostgresCheckpointOffloadTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(20);

	private static final String LARGE = "documents";

	@Container
	static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:17-alpine");

	private final String namespace = UUID.randomUUID().toString();

	private PGSimpleDataSource dataSource;

	@BeforeEach
	void setup() {
		dataSource = new PGSimpleDataSource();
		dataSource.setURL(POSTGRES.getJdbcUrl());
		dataSource.setUser(POSTGRES.getUsername());
		dataSource.setPassword(POSTGRES.getPassword());
		new PostgresCheckpointBlobStore(dataSource, namespace).initialize();
	}

	@AfterEach
	void disableCollection() {
		new PostgresCheckpointBlobStore(dataSource, namespace).setDeletionEnabled(false);
	}

	@Test
	void existingPublishedSchemaDefaultsToBareStateUntilTheStoredCutover() throws Exception {
		newSaver();
		try (var published = new PublishedCheckpointSaver()) {
			var scoped = scopedDataSource("bridge_" + UUID.randomUUID().toString().replace("-", ""));
			var builder = published.builder("postgresql.PostgresSaver");
			published.configure(builder, "datasource", DataSource.class, scoped);
			published.configure(builder, "maxCachedThreads", int.class, 0);
			var old = published.build(builder);
			var run = thread();
			String name = run.threadId().orElseThrow();
			published.write(old, name, Map.of("progress", "published"));
			var bridge = PostgresSaver.builder().datasource(scoped).build();
			assertEquals("published", bridge.get(run).orElseThrow().getState().get("progress"));

			bridge.put(run, Checkpoint.builder().nodeId(START).nextNodeId(END)
					.state(Map.of("progress", "bridge")).build());
			var rolledBack = published.build(builder);
			assertEquals("bridge", published.read(rolledBack, name, "progress"));
			published.write(rolledBack, name, Map.of("progress", "before cutover"));
			assertEquals(0, countRows(scoped, "SELECT count(*) FROM GraphCheckpoint WHERE state_data ? 'blobReferences'"));

			bridge.activateCheckpointV1Writes();
			assertThrows(Exception.class, () -> published.write(old, name, Map.of("progress", "late")));
			assertEquals("before cutover", bridge.get(run).orElseThrow().getState().get("progress"));
			var after = Checkpoint.builder().nodeId(START).nextNodeId(END)
				.state(Map.of("progress", "after cutover")).build();
			bridge.put(run, after);
			assertEquals("checkpoint-v1", storedPayload(scoped, after.getId()).get("__spring_ai_alibaba_checkpoint_format__"));
			assertEquals("after cutover", bridge.get(run).orElseThrow().getState().get("progress"));

			var largeRun = thread();
			var definition = graph(true);
			var meters = new SimpleMeterRegistry();
			var blobs = new PostgresCheckpointBlobStore(scoped, namespace, meters, Duration.ofMinutes(1));
			var config = CompileConfig.builder().saverConfig(SaverConfig.builder().register(bridge).build())
				.checkpointBlobStore(blobs).externalizeCheckpointKeys(LARGE).interruptBefore("finish").build();
			definition.compile(config).stream(Map.of(LARGE, new byte[10 * 1024 * 1024]), largeRun).blockLast(TIMEOUT);

			var fresh = PostgresSaver.builder().datasource(scoped).createOption(CreateOption.CREATE_NONE).build();
			var cold = definition.compile(CompileConfig.builder(config)
				.saverConfig(SaverConfig.builder().register(fresh).build()).build());
			var completed = cold.stream(Map.of(), largeRun.withResume()).blockLast(TIMEOUT).state();
			assertEquals(true, completed.value("done").orElseThrow());
			var reads = meters.summary("spring.ai.alibaba.checkpoint.resume.blob.reads");
			assertEquals(1, reads.count());
			assertEquals(0, reads.totalAmount());
			assertEquals(0, meters.summary("spring.ai.alibaba.checkpoint.resume.blob.bytes").totalAmount());
		}
	}

	@Test
	void untrackedValuesStayInMemoryAcrossSerialPauseAndCanBeResupplied() throws Exception {
		UntrackedCheckpointTest.verifySerialPause(config(newSaver(), new CountingBlobStore()),
				config(newSaver(), new CountingBlobStore()));
	}

	@Test
	void untrackedParallelWritesAreOmittedAndCompletedTasksAreReused() throws Exception {
		UntrackedCheckpointTest.verifyParallelPause(config(newSaver(), new CountingBlobStore()),
				config(newSaver(), new CountingBlobStore()));
	}

	@Test
	void resumedAndForkedPathBranchesReceiveUntrackedInputsFromTheParent() throws Exception {
		UntrackedCheckpointTest.verifyForkedPath(config(newSaver(), new CountingBlobStore()),
				config(newSaver(), new CountingBlobStore()));
	}

	@Test
	void upgradedInstancesWithDifferentSwitchesCannotOverwriteAnActiveRun() throws Exception {
		var gate = new CompletableFuture<Map<String, Object>>();
		var entered = new CountDownLatch(1);
		var plainCalls = new AtomicInteger();
		var definition = new StateGraph(() -> Map.of(LARGE, new AppendStrategy()))
			.addNode("work", (state, run) -> {
				if ("held".equals(state.value("mode").orElse(null))) {
					entered.countDown();
					return gate;
				}
				if ("plain".equals(state.value("mode").orElse(null))) {
					plainCalls.incrementAndGet();
					return completedFuture(Map.of(LARGE, "plain"));
				}
				return completedFuture(Map.of());
			})
			.addEdge(START, "work").addEdge("work", END);
		var writerSaver = newSaver();
		var otherSaver = newSaver();
		var delta = definition.compile(CompileConfig.builder(config(new DelegatingSaver(writerSaver), new CountingBlobStore()))
			.checkpointDeltaKeys(LARGE).build());
		var plain = definition.compile(CompileConfig.builder(config(otherSaver, new CountingBlobStore()))
			.taskCheckpoints(false).build());
		var noBlobStore = new StateGraph().addEdge(START, END).compile(CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(new DelegatingSaver(otherSaver)).build()).build());
		var thread = thread();
		delta.invoke(Map.of(LARGE, List.of("base")), thread);
		var pool = Executors.newSingleThreadExecutor();
		try {
			var writing = pool.submit(() -> delta.invoke(Map.of("mode", "held"), thread));
			assertTrue(entered.await(10, TimeUnit.SECONDS));
			assertThrows(IllegalStateException.class, () -> plain.invoke(Map.of("mode", "plain"), thread));
			assertThrows(IllegalStateException.class, () -> noBlobStore.invoke(Map.of(), thread));
			assertThrows(IllegalStateException.class, () -> otherSaver.put(thread,
				Checkpoint.builder().nodeId(START).nextNodeId(END).state(Map.of()).build()));
			assertThrows(IllegalStateException.class, () -> otherSaver.release(thread));
			assertEquals(0, plainCalls.get());
			gate.complete(Map.of(LARGE, "held"));
			writing.get(10, TimeUnit.SECONDS);
			plain.invoke(Map.of("mode", "plain"), thread);
			assertEquals(List.of("base", "held", "plain"), delta.getState(thread).state().value(LARGE).orElseThrow());
			assertEquals(1, plainCalls.get());
		}
		finally {
			gate.complete(Map.of());
			pool.shutdownNow();
		}
	}

	@Test
	void transactionalBlobStoreRequiresACompatibleSaver() throws Exception {
		newSaver();
		var config = config(MemorySaver.builder().build(), new CountingBlobStore());
		var definition = graph(false);
		assertThrows(IllegalArgumentException.class, () -> definition.compile(config));
	}

	@Test
	void postgresRejectsUntrackedSendInputsOnlyWhenPersistingDispatch() throws Exception {
		UntrackedCheckpointTest.verifySends(config(newSaver(), new CountingBlobStore()));
	}

	@Test
	void optingOutOfTrackingHidesAnOldExternalValueWithoutReadingOrDeletingIt() throws Exception {
		String key = UntrackedCheckpointTest.TEMPORARY;
		var saver = newSaver();
		var writer = new CountingBlobStore();
		var thread = thread();
		var definition = new StateGraph().addEdge(START, END);
		definition.compile(CompileConfig.builder(config(saver, writer)).externalizeCheckpointKeys(key).build())
			.invoke(Map.of(key, "previously durable"), thread);
		var historical = saver.get(thread).orElseThrow();
		var historicalConfig = thread.withCheckPointId(historical.getId());

		var cold = new CountingBlobStore();
		var graph = definition.compile(CompileConfig.builder(config(newSaver(), cold)).untrackedCheckpointKeys(key).build());
		assertTrue(graph.getState(historicalConfig).state().value(key).isEmpty());
		assertEquals(0, cold.reads());
		var withoutStore = definition.compile(CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(newSaver()).build()).untrackedCheckpointKeys(key).build());
		assertTrue(withoutStore.getState(historicalConfig).state().value(key).isEmpty());
		graph.invoke(Map.of(), thread);
		assertFalse(saver.get(thread).orElseThrow().externalValues().containsKey(key));
		assertTrue(saver.get(historicalConfig).orElseThrow().externalValues().containsKey(key));
		assertEquals(0, cold.reads());
		expireLeases();
		assertEquals(0, collectTwice(writer.store));
		assertEquals(1, objectCount());
	}

	@Test
	void resumesPublishedBareStateAndWritesTheUnifiedFormat() throws Exception {
		dataSource = scopedDataSource("bare_" + UUID.randomUUID().toString().replace("-", ""));
		var saver = newSaver();
		var thread = thread();
		saver.prepareLegacyCheckpointWrites();
		var legacy = insertBareState(thread);
		saver.activateCheckpointV1Writes();
		var blobs = new CountingBlobStore();
		var restarted = graph(false).compile(config(newSaver(), blobs));
		var output = restarted.stream(Map.of(), legacy.withResume()).blockLast(TIMEOUT).state();
		assertEquals("legacy", output.value("observed").orElseThrow());
		assertEquals(0, blobs.reads());
		assertFalse(saver.get(legacy).orElseThrow().hasExternalFormat());
		assertEquals("checkpoint-v1", saver.get(legacy).orElseThrow().getState()
			.get("__spring_ai_alibaba_checkpoint_format__"));
		var stored = newSaver().get(thread).orElseThrow();
		assertEquals("checkpoint-v1", stored.stateForStorage().get("__spring_ai_alibaba_checkpoint_format__"));
		assertTrue(stored.hasExternalFormat());
		assertFalse(stored.getState().containsKey(LARGE));
		assertEquals(1, objectCount());
	}

	@Test
	void rollingCompatibilityRunsOrdinaryCompiledSubgraphsAndWritesBareState() throws Exception {
		var scoped = scopedDataSource("rolling_compiled_child");
		var saver = PostgresSaver.builder().datasource(scoped).build();
		var config = CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build()).build();
		var child = new StateGraph(() -> Map.of("items", new AppendStrategy()))
			.addNode("childWrite", (state, run) -> completedFuture(Map.of("items", "child")))
			.addEdge(START, "childWrite").addEdge("childWrite", END).compile(config);
		var graph = new StateGraph(() -> Map.of("items", new AppendStrategy()))
			.addNode("subgraph", child).addEdge(START, "subgraph").addEdge("subgraph", END).compile(config);
		var thread = thread();
		saver.prepareLegacyCheckpointWrites();
		assertEquals(List.of("input", "child"), graph.invoke(Map.of("items", List.of("input")), thread)
			.orElseThrow().value("items").orElseThrow());
		assertEquals(0, countRows(scoped, "SELECT count(*) FROM GraphCheckpoint WHERE state_data ? 'blobReferences'"));
		assertTrue(saver.list(thread).stream().allMatch(cp -> cp.runtimeData().isEmpty()));
		saver.activateCheckpointV1Writes();
		assertEquals(List.of("input", "child", "child"), graph.invoke(Map.of(), thread)
			.orElseThrow().value("items").orElseThrow());
		assertTrue(countRows(scoped, "SELECT count(*) FROM GraphCheckpoint WHERE state_data ? 'blobReferences'") > 0);
	}

	@Test
	void defaultTaskModeResumesAndForksAnInterruptedMultiNodePathWithoutRerunningWork() throws Exception {
		var prepare = new AtomicInteger();
		var sibling = new AtomicInteger();
		var definition = interruptedPath(prepare, sibling);
		var thread = thread();
		var first = definition.compile(CompileConfig.builder(config(newSaver(), new CountingBlobStore()))
			.taskCheckpoints(false).untrackedCheckpointKeys("tmp").build());
		var pause = assertInstanceOf(InterruptionMetadata.class,
			first.stream(Map.of("tmp", "initial"), thread).blockLast(TIMEOUT));
		var cold = definition.compile(CompileConfig.builder(config(newSaver(), new CountingBlobStore()))
			.taskCheckpoints(false).untrackedCheckpointKeys("tmp").build());
		var source = cold.getState(thread).config();
		var fork = cold.forkState(source, Map.of("forked", true), null);
		assertEquals("from-fork", cold.stream(Map.of("tmp", "from-fork"),
				RunnableConfig.builder(fork).addHumanFeedback(pause).build()).blockLast(TIMEOUT)
			.state().value("read").orElseThrow());
		var nextFork = cold.forkState(source, Map.of(), null);
		assertEquals("from-history", cold.stream(Map.of("tmp", "from-history"),
				RunnableConfig.builder(nextFork).addHumanFeedback(pause).build()).blockLast(TIMEOUT)
			.state().value("read").orElseThrow());
		assertEquals(1, prepare.get());
		assertEquals(1, sibling.get());
		var direct = thread();
		var directPause = assertInstanceOf(InterruptionMetadata.class,
			first.stream(Map.of("tmp", "initial"), direct).blockLast(TIMEOUT));
		assertEquals("cold", cold.stream(Map.of("tmp", "cold"),
				RunnableConfig.builder(direct).addHumanFeedback(directPause).build()).blockLast(TIMEOUT)
			.state().value("read").orElseThrow());
		assertEquals(2, prepare.get());
		assertEquals(2, sibling.get());
	}

	@Test
	void historicalSubgraphForkUsesTheExactChildEvenAfterAnotherTurnPauses() throws Exception {
		var scoped = scopedDataSource("historical_exact_child");
		var saver = PostgresSaver.builder().datasource(scoped).build();
		var blobs = new PostgresCheckpointBlobStore(scoped, namespace);
		blobs.setDeletionEnabled(true);
		var config = CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build())
			.checkpointBlobStore(blobs).externalizeCheckpointKeys(LARGE).build();
		var calls = new AtomicInteger();
		var child = new StateGraph()
			.addNode("before", (state, run) -> {
				calls.incrementAndGet();
				return completedFuture(Map.of("childInput", state.value("round").orElseThrow()));
			})
			.addNode("finish", (state, run) -> completedFuture(Map.of("childResult", state.value("childInput").orElseThrow())))
			.addEdge(START, "before").addEdge("before", "finish").addEdge("finish", END)
			.compile(CompileConfig.builder(config).interruptBefore("finish").build());
		var parent = new StateGraph().addNode("sub", child)
			.addEdge(START, "sub").addEdge("sub", END).compile(config);
		var thread = RunnableConfig.builder(thread()).checkpointsNumRetained(3).build();
		assertInstanceOf(InterruptionMetadata.class, parent.stream(Map.of("round", "first"), thread).blockLast(TIMEOUT));
		var early = parent.getState(thread).config();
		var childRef = ChildCheckpoint.decode(saver.get(early).orElseThrow().runtimeData().get(ChildCheckpoint.KEY)).orElseThrow();
		assertEquals("first", saver.get(childRef.select(thread)).orElseThrow().getState().get("childInput"));
		assertEquals("first", parent.stream(Map.of(), thread.withResume()).blockLast(TIMEOUT)
			.state().value("childResult").orElseThrow());
		assertInstanceOf(InterruptionMetadata.class, parent.stream(Map.of("round", "second"), thread).blockLast(TIMEOUT));
		var later = parent.getState(thread).config();
		var laterRef = ChildCheckpoint.decode(saver.get(later).orElseThrow().runtimeData().get(ChildCheckpoint.KEY)).orElseThrow();
		assertFalse(childRef.checkpointId().equals(laterRef.checkpointId()));
		assertTrue(saver.get(childRef.select(thread)).isPresent());
		saver.release(laterRef.select(thread));
		assertTrue(saver.get(childRef.select(thread)).isEmpty());
		try (var connection = scoped.getConnection(); var statement = connection.createStatement()) {
			statement.executeUpdate("UPDATE GraphThread SET archived_at = clock_timestamp() - interval '2 days' WHERE is_released");
		}
		assertEquals(0, saver.checkpointStorage(blobs).pruneArchivedThreads(Duration.ofDays(1), 10));
		assertTrue(countRows(scoped, "SELECT count(*) FROM graph_checkpoint_child_ref") > 0);
		var fork = parent.forkState(early, Map.of(), null);
		assertEquals("first", parent.stream(Map.of(), fork.withResume()).blockLast(TIMEOUT)
			.state().value("childResult").orElseThrow());
		assertEquals(2, calls.get());
	}

	@Test
	void failedParentForkRollsBackChildCheckpointsAndBlobReferences() throws Exception {
		var scoped = scopedDataSource("atomic_fork_failure");
		var saver = PostgresSaver.builder().datasource(scoped).build();
		var blobs = new PostgresCheckpointBlobStore(scoped, namespace);
		var config = CompileConfig.builder().saverConfig(SaverConfig.builder().register(new DelegatingSaver(saver)).build())
			.checkpointBlobStore(blobs).externalizeCheckpointKeys(LARGE).taskCheckpoints(true).build();
		var graph = interruptedPath(new AtomicInteger(), new AtomicInteger()).compile(config);
		var thread = RunnableConfig.builder().threadId("root-fork-failure").build();
		assertInstanceOf(InterruptionMetadata.class, graph.stream(Map.of(LARGE, "original"), thread).blockLast(TIMEOUT));
		var source = graph.getState(thread).config();
		var checkpoints = countRows(scoped, "SELECT count(*) FROM GraphCheckpoint");
		var threads = countRows(scoped, "SELECT count(*) FROM GraphThread");
		var refs = countRows(scoped, "SELECT count(*) FROM graph_checkpoint_blob_ref");
		var childRefs = countRows(scoped, "SELECT count(*) FROM graph_checkpoint_child_ref");
		var bodies = countRows(scoped, "SELECT count(*) FROM graph_checkpoint_blob");
		try (var connection = scoped.getConnection(); var statement = connection.createStatement()) {
			statement.execute("""
					CREATE FUNCTION test_fail_parent_fork() RETURNS trigger
					LANGUAGE plpgsql AS $body$
					BEGIN
					    IF EXISTS (SELECT 1 FROM GraphThread WHERE thread_id = NEW.thread_id
					            AND thread_name = 'root-fork-failure') THEN
					        RAISE EXCEPTION 'test parent fork write failure';
					    END IF;
					    RETURN NEW;
					END
					$body$;
					CREATE TRIGGER test_fail_parent_fork BEFORE INSERT ON GraphCheckpoint
					FOR EACH ROW EXECUTE FUNCTION test_fail_parent_fork()
					""");
			try {
				var failure = assertThrows(SQLException.class, () -> graph.forkState(source, Map.of(LARGE, "failed"), null));
				assertTrue(failure.getMessage().contains("test parent fork write failure"));
				assertEquals(checkpoints, countRows(scoped, "SELECT count(*) FROM GraphCheckpoint"));
				assertEquals(threads, countRows(scoped, "SELECT count(*) FROM GraphThread"));
				assertEquals(refs, countRows(scoped, "SELECT count(*) FROM graph_checkpoint_blob_ref"));
				assertEquals(childRefs, countRows(scoped, "SELECT count(*) FROM graph_checkpoint_child_ref"));
				assertEquals(bodies, countRows(scoped, "SELECT count(*) FROM graph_checkpoint_blob"));
				assertFalse(blobs.collectGarbage(Duration.ZERO, 10).deletionEnabled());
			}
			finally {
				statement.execute("DROP TRIGGER test_fail_parent_fork ON GraphCheckpoint");
			}
		}
		var retried = graph.forkState(source, Map.of(LARGE, "retried"), null);
		assertEquals("retried", graph.getState(retried).state().value(LARGE).orElseThrow());
		assertEquals(threads + 1, countRows(scoped, "SELECT count(*) FROM GraphThread"));
	}

	private static StateGraph interruptedPath(AtomicInteger prepare, AtomicInteger sibling) throws Exception {
		return new StateGraph()
			.addNode("prepare", (state, run) -> {
				prepare.incrementAndGet();
				return completedFuture(Map.of("prepared", true));
			})
			.addNode("pause", (state, run) -> state.value("paused").isEmpty()
				? completedFuture(new NodePause(InterruptionMetadata.builder("pause", state)
					.interruptionId("path-approval").build()).withUpdates(Map.of("paused", true)))
				: completedFuture(Map.of("read", state.value("tmp").orElse("missing"))))
			.addNode("sibling", (state, run) -> {
				sibling.incrementAndGet();
				return completedFuture(Map.of("sibling", true));
			})
			.addNode("join", (state, run) -> completedFuture(Map.of("joined", true)))
			.addEdge(START, "prepare").addEdge(START, "sibling").addEdge("prepare", "pause")
			.addEdge("pause", "join").addEdge("sibling", "join").addEdge("join", END);
	}

	private static long countRows(PGSimpleDataSource source, String query) throws SQLException {
		try (var connection = source.getConnection(); var statement = connection.createStatement();
				var rows = statement.executeQuery(query)) {
			rows.next();
			return rows.getLong(1);
		}
	}

	@Test
	void projectedPostgresPayloadDoesNotRunTheBusinessStateFactory() throws Exception {
		var strict = new SpringAIJacksonStateSerializer(data -> {
			if (!data.containsKey(LARGE)) {
				throw new IllegalArgumentException("Factory requires complete business state");
			}
			return new OverAllState(data);
		});
		var definition = new StateGraph("strict", Map::of, strict).addEdge(START, END);
		var saver = newSaver();
		var graph = definition.compile(config(saver, new CountingBlobStore()));
		var thread = thread();
		graph.invoke(Map.of(LARGE, "business state"), thread);
		var stored = saver.get(thread).orElseThrow();
		assertFalse(stored.getState().containsKey(LARGE));
		assertTrue(stored.externalValues().containsKey(LARGE));
		assertEquals("business state", graph.getState(thread).state().value(LARGE).orElseThrow());
	}

	@Test
	void rollingUpgradeWritesPublishedStateUntilTheSharedCutover() throws Exception {
		newSaver();
		var scoped = scopedDataSource("checkpoint_rollout");
		var first = PostgresSaver.builder().datasource(scoped).build();
		var second = PostgresSaver.builder().datasource(scoped).build();
		var blobStore = new PostgresCheckpointBlobStore(scoped, namespace);
		first.prepareLegacyCheckpointWrites();
		var thread = thread();
		var checkpoint = Checkpoint.builder().nodeId(START).nextNodeId(END).state(Map.of("published", true)).build();
		var saved = second.put(thread, checkpoint);
		assertEquals(checkpoint.getState(), storedPayload(scoped, checkpoint.getId()));
		assertThrows(IllegalStateException.class, () -> second.put(thread,
				checkpoint.withRuntimeData(Map.of("required", true))));
		assertThrows(IllegalStateException.class, () -> blobStore.setDeletionEnabled(true));
		var pool = Executors.newSingleThreadExecutor();
		try (var stale = scoped.getConnection(); var statement = stale.createStatement();
				var legacyWriter = scoped.getConnection(); var writer = legacyWriter.createStatement();
				var observer = scoped.getConnection()) {
			stale.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
			stale.setAutoCommit(false);
			statement.execute("SELECT 1 FROM graph_checkpoint_write_format");
			legacyWriter.setAutoCommit(false);
			assertEquals(1, writer.executeUpdate("UPDATE GraphCheckpoint SET state_data = state_data"));
			var cutover = pool.submit(() -> {
				first.activateCheckpointV1Writes();
				return null;
			});
			awaitBlockedLock(observer, """
					SELECT 1 FROM pg_locks WHERE relation = 'graphcheckpoint'::regclass
					    AND mode = 'ShareRowExclusiveLock' AND NOT granted
					""");
			legacyWriter.commit();
			cutover.get(10, TimeUnit.SECONDS);
			var failed = assertThrows(SQLException.class, () -> statement.executeUpdate("""
					INSERT INTO GraphCheckpoint(checkpoint_id, thread_id, node_id, next_node_id, state_data, state_content_type)
					SELECT '%s', thread_id, node_id, next_node_id, state_data, state_content_type FROM GraphCheckpoint
					""".formatted(UUID.randomUUID())));
			assertEquals("40001", failed.getSQLState());
		}
		finally {
			pool.shutdownNow();
		}
		try (var old = scoped.getConnection(); var statement = old.createStatement()) {
			assertThrows(SQLException.class, () -> statement.executeUpdate("""
					UPDATE GraphCheckpoint SET state_data = state_data WHERE NOT state_data ? 'blobReferences'
					"""));
		}
		var next = Checkpoint.builder().nodeId(START).nextNodeId(END).state(Map.of("new", true)).build();
		second.put(thread, next);
		assertEquals("checkpoint-v1", storedPayload(scoped, next.getId()).get("__spring_ai_alibaba_checkpoint_format__"));
		assertEquals(checkpoint.getState(), first.get(saved).orElseThrow().getState());
		assertThrows(IllegalStateException.class, second::prepareLegacyCheckpointWrites);
	}

	@Test
	void migratesPublishedTablesAndPreservesTheirSavedAtHistoryOrder() throws Exception {
		newSaver();
		var scoped = scopedDataSource("checkpoint_published_schema");
		var thread = thread();
		var threadId = UUID.randomUUID();
		var latest = UUID.randomUUID();
		var older = UUID.randomUUID();
		try (var connection = scoped.getConnection(); var statement = connection.createStatement()) {
			statement.execute("""
					CREATE TABLE GraphThread (
					    thread_id uuid PRIMARY KEY, thread_name varchar(255), is_released boolean NOT NULL DEFAULT false);
					CREATE TABLE GraphCheckpoint (
					    checkpoint_id uuid PRIMARY KEY, parent_checkpoint_id uuid, thread_id uuid NOT NULL,
					    node_id varchar(255), next_node_id varchar(255), state_data jsonb NOT NULL,
					    state_content_type varchar(100) NOT NULL, saved_at timestamptz DEFAULT CURRENT_TIMESTAMP,
					    FOREIGN KEY (thread_id) REFERENCES GraphThread(thread_id) ON DELETE CASCADE);
					""");
			statement.executeUpdate("INSERT INTO GraphThread(thread_id, thread_name) VALUES ('%s', '%s')"
				.formatted(threadId, thread.threadId().orElseThrow()));
			var serializer = StateGraph.DEFAULT_JACKSON_SERIALIZER;
			var state = Base64.getEncoder().encodeToString(serializer.dataToBytes(Map.of("published", true)));
			try (var insert = connection.prepareStatement("""
					INSERT INTO GraphCheckpoint(checkpoint_id, thread_id, node_id, next_node_id, state_data,
					    state_content_type, saved_at)
					VALUES (?, ?, '__START__', '__END__', jsonb_build_object('binaryPayload', ?::text), ?, ?::timestamptz)
					""")) {
				insert.setObject(1, latest);
				insert.setObject(2, threadId);
				insert.setString(3, state);
				insert.setString(4, serializer.contentType());
				insert.setString(5, "2025-01-02T00:00:00Z");
				insert.executeUpdate();
				insert.setObject(1, older);
				insert.setString(5, "2025-01-01T00:00:00Z");
				insert.executeUpdate();
			}
		}
		var saver = PostgresSaver.builder().datasource(scoped).build();
		assertEquals(Map.of("published", true), saver.get(thread).orElseThrow().getState());
		assertEquals(latest.toString(), saver.get(thread).orElseThrow().getId());
		assertEquals(List.of(latest.toString(), older.toString()), saver.list(thread).stream().map(Checkpoint::getId).toList());
		saver.prepareLegacyCheckpointWrites();
		saver.activateCheckpointV1Writes();
		var after = Checkpoint.builder().nodeId(START).nextNodeId(END).state(Map.of()).build();
		saver.put(thread, after);
		assertEquals(after.getId(), saver.get(thread).orElseThrow().getId());
	}

	private PGSimpleDataSource scopedDataSource(String schema) throws SQLException {
		try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute("CREATE SCHEMA " + schema);
		}
		var scoped = new PGSimpleDataSource();
		scoped.setURL(POSTGRES.getJdbcUrl());
		scoped.setUser(POSTGRES.getUsername());
		scoped.setPassword(POSTGRES.getPassword());
		scoped.setCurrentSchema(schema + ",public");
		return scoped;
	}

	private static Map<String, Object> storedPayload(PGSimpleDataSource source, String id) throws Exception {
		try (var connection = source.getConnection(); var statement = connection.prepareStatement("""
				SELECT state_data->>'binaryPayload' FROM GraphCheckpoint WHERE checkpoint_id = ?
				""")) {
			statement.setObject(1, UUID.fromString(id));
			try (var rows = statement.executeQuery()) {
				assertTrue(rows.next());
				return StateGraph.DEFAULT_JACKSON_SERIALIZER.dataFromBytes(Base64.getDecoder().decode(rows.getString(1)));
			}
		}
	}

	private RunnableConfig insertBareState(RunnableConfig thread) throws Exception {
		var threadId = UUID.randomUUID();
		var id = UUID.randomUUID();
		var serializer = StateGraph.DEFAULT_JACKSON_SERIALIZER;
		var bytes = serializer.dataToBytes(Map.of(LARGE, "legacy", "read", true,
				"__spring_ai_alibaba_checkpoint_format__", "checkpoint-v1"));
		try (var connection = dataSource.getConnection();
				var insertThread = connection.prepareStatement("INSERT INTO GraphThread(thread_id, thread_name) VALUES (?, ?)");
				var insertCheckpoint = connection.prepareStatement("""
						INSERT INTO GraphCheckpoint(checkpoint_id, thread_id, node_id, next_node_id, state_data, state_content_type)
						VALUES (?, ?, ?, 'finish', jsonb_build_object('binaryPayload', ?::text), ?)
						""")) {
			insertThread.setObject(1, threadId);
			insertThread.setString(2, thread.threadId().orElseThrow());
			insertThread.executeUpdate();
			insertCheckpoint.setObject(1, id);
			insertCheckpoint.setObject(2, threadId);
			insertCheckpoint.setString(3, START);
			insertCheckpoint.setString(4, Base64.getEncoder().encodeToString(bytes));
			insertCheckpoint.setString(5, serializer.contentType());
			insertCheckpoint.executeUpdate();
		}
		return thread.withCheckPointId(id.toString());
	}

	@Test
	void coldResumeAndUninspectedOutputsDoNotFetchTheTenMegabyteBody() throws Exception {
		var payload = new byte[10 * 1024 * 1024];
		payload[0] = 23;
		payload[payload.length - 1] = 42;
		var thread = thread();
		var definition = graph(true);
		var initial = definition.compile(config(newSaver(), new CountingBlobStore(), "finish"));
		initial.stream(Map.of(LARGE, payload), thread).blockLast(TIMEOUT);
		var saved = newSaver().get(thread).orElseThrow();
		assertTrue(saved.externalValues().containsKey(LARGE));
		assertFalse(saved.getState().containsKey(LARGE));

		var cold = new CountingBlobStore();
		var restarted = definition.compile(config(new DelegatingSaver(newSaver()), cold, "finish"));
		var result = restarted.stream(Map.of(), thread.withResume()).blockLast(TIMEOUT).state();
		assertEquals(true, result.value("done").orElseThrow());
		assertTrue(result.data().keySet().contains(LARGE));
		assertTrue(result.data().entrySet().stream().anyMatch(entry -> entry.getKey().equals(LARGE)));
		assertFalse(restarted.getStateHistory(thread).isEmpty());
		assertEquals(0, cold.reads());
		assertEquals(0, cold.writtenBytes());
		var events = restarted.streamEvents(Map.of(), thread.withCheckPointId(saved.getId()).withResume())
			.collectList().block(TIMEOUT);
		assertTrue(events.stream().anyMatch(event -> event.type() == RunEvent.Type.RUN_COMPLETED));
		assertEquals(0, cold.reads());
		var resumeReads = cold.meters.summary("spring.ai.alibaba.checkpoint.resume.blob.reads");
		assertEquals(2, resumeReads.count());
		assertEquals(0, resumeReads.totalAmount());
		assertEquals(0, cold.meters.summary("spring.ai.alibaba.checkpoint.resume.blob.bytes").totalAmount());
		assertArrayEquals(payload, restarted.getState(thread).state().value(LARGE, byte[].class).orElseThrow());
		assertEquals(1, cold.reads());
		assertEquals(1, objectCount());

		var view = restarted.getState(thread).state();
		assertArrayEquals(payload, (byte[]) view.data().get(LARGE));
		assertArrayEquals(payload, view.value(LARGE, byte[].class).orElseThrow());
		assertEquals(2, cold.reads());
	}

	@Test
	void removingAnExternalKeyFromAColdWritersSelectionKeepsItsUnopenedReference() throws Exception {
		var thread = thread();
		var graph = graph(false);
		var writer = newSaver();
		graph.compile(config(writer, new CountingBlobStore(), "finish"))
			.stream(Map.of(LARGE, new byte[10 * 1024 * 1024]), thread).blockLast(TIMEOUT);
		var ref = writer.get(thread).orElseThrow().externalValues().get(LARGE);

		var cold = new CountingBlobStore();
		var newSaver = newSaver();
		var nextConfig = CompileConfig.builder().saverConfig(SaverConfig.builder().register(newSaver).build())
			.checkpointBlobStore(cold.store).externalizeCheckpointKeys("other").build();
		var last = graph.compile(nextConfig).stream(Map.of(), thread.withResume()).blockLast(TIMEOUT);
		assertEquals(true, last.state().value("done").orElseThrow());
		assertEquals(0, cold.reads());
		assertEquals(0, cold.meters.counter("spring.ai.alibaba.checkpoint.blob.read.bytes").count());
		assertEquals(0, cold.writtenBytes());
		assertEquals(ref, newSaver.get(thread).orElseThrow().externalValues().get(LARGE));
		assertEquals(1, objectCount());
	}

	@Test
	void deltaCheckpointMatchesAnAliasedMutationBeforeTheEventOnlyCommit() throws Exception {
		var value = new LinkedHashMap<String, Object>();
		value.put("status", "before");
		var live = new AtomicReference<Object>();
		var definition = new StateGraph(() -> Map.of(LARGE, new AppendStrategy()))
			.addNode("append", (state, run) -> completedFuture(Map.of(LARGE, value)))
			.addNode("read", (state, run) -> {
				live.set(state.value(LARGE).orElseThrow());
				return completedFuture(Map.of());
			})
			.addEdge(START, "append")
			.addConditionalEdges("append", edge_async(state -> {
				value.put("status", "after");
				return "read";
			}), Map.of("read", "read"))
			.addEdge("read", END);
		var saver = newSaver();
		var first = definition.compile(CompileConfig.builder(config(saver, new CountingBlobStore()))
			.checkpointDeltaKeys(LARGE).build());
		var thread = thread();
		first.streamEvents(Map.of(LARGE, List.of("base")), thread).collectList().block(TIMEOUT);
		var appended = saver.list(thread).stream().filter(cp -> cp.getNodeId().equals("append")).findFirst().orElseThrow();
		var cold = definition.compile(config(newSaver(), new CountingBlobStore()));
		var observed = cold.getState(thread.withCheckPointId(appended.getId())).state().value(LARGE).orElseThrow();
		assertEquals(List.of("base", Map.of("status", "after")), live.get());
		assertEquals(live.get(), observed);
		assertFalse(appended.externalValues().get(LARGE).containsKey("deltaParts"));
	}

	@Test
	void aNodeCanMutateAnExternalListWithoutChangingItsHistoricalVersion() throws Exception {
		var thread = thread();
		var definition = new StateGraph(() -> Map.of(LARGE, new ReplaceStrategy()))
			.addNode("edit", (state, run) -> {
				state.<List<String>>value(LARGE).orElseThrow().add("second");
				return completedFuture(Map.of());
			})
			.addEdge(START, "edit").addEdge("edit", END);
		var writer = definition.compile(config(newSaver(), new CountingBlobStore(), "edit"));
		writer.stream(Map.of(LARGE, new ArrayList<>(List.of("first"))), thread).blockLast(TIMEOUT);
		var original = writer.getState(thread).config();

		var restarted = definition.compile(config(newSaver(), new CountingBlobStore(), "edit"));
		restarted.stream(Map.of(), original.withResume()).blockLast(TIMEOUT);
		assertEquals(List.of("first", "second"), restarted.getState(thread).state().data().get(LARGE));
		assertEquals(List.of("first"), restarted.getState(original).state().data().get(LARGE));
		assertEquals(2, objectCount());
	}

	@Test
	void forksTheHistoricalVersionAndOverwritesWithoutReadingThePreviousBody() throws Exception {
		var thread = thread();
		var definition = graph(true);
		var writer = definition.compile(config(newSaver(), new CountingBlobStore(), "finish"));
		writer.stream(Map.of(LARGE, "original"), thread).blockLast(TIMEOUT);
		var original = writer.getState(thread).config();

		var cold = new CountingBlobStore();
		var restarted = definition.compile(config(newSaver(), cold, "finish"));
		var changed = restarted.forkState(original, Map.of(LARGE, "replacement", "read", true), null);
		var historical = restarted.forkState(original, Map.of("read", true), null);
		assertEquals(0, cold.reads());
		assertEquals(2, objectCount());
		expireLeases();
		assertEquals(0, collectTwice(cold.store));

		assertEquals("original", restarted.stream(Map.of(), historical.withResume()).blockLast(TIMEOUT)
			.state().value("observed").orElseThrow());
		assertEquals("replacement", restarted.stream(Map.of(), changed.withResume()).blockLast(TIMEOUT)
			.state().value("observed").orElseThrow());
		assertEquals("original", restarted.getState(original).state().value(LARGE).orElseThrow());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void parallelPauseRestoresTheOriginalDispatchAndPausedWriteVersions(boolean readPayload) throws Exception {
		var paused = "paused-body-" + "x".repeat(128 * 1024);
		var sent = "dispatch-body-" + "y".repeat(128 * 1024);
		var routes = new AtomicInteger();
		var siblings = new AtomicInteger();
		var definition = new StateGraph(() -> Map.of(LARGE, new ReplaceStrategy(), "results", new AppendStrategy()))
			.addNode("route", node_async((state, run) -> {
				routes.incrementAndGet();
				return MultiCommand.dispatch(List.of(new Send("worker", Map.of(LARGE, sent)), new Send("sibling")),
						Map.of());
			}), Map.of("worker", "worker", "sibling", "sibling"))
			.addNode("worker", (state, run) -> {
				if (state.value("paused").isEmpty()) {
					if (readPayload) {
						assertEquals(sent, state.value(LARGE, String.class).orElseThrow());
					}
					return completedFuture(new NodePause(InterruptionMetadata.builder("worker", state).build())
						.withUpdates(Map.of(LARGE, paused, "paused", true)));
				}
				if (readPayload) {
					assertEquals(paused, state.value(LARGE, String.class).orElseThrow());
				}
				return completedFuture(Map.of("results", "resumed"));
			})
			.addNode("sibling", (state, run) -> {
				siblings.incrementAndGet();
				return completedFuture(Map.of("results", "sibling"));
			})
			.addEdge(START, "route").addEdge("worker", END).addEdge("sibling", END);
		var thread = thread();
		var initial = definition.compile(config(newSaver(), new CountingBlobStore()));
		var interruption = assertInstanceOf(InterruptionMetadata.class,
				initial.stream(Map.of(), thread).blockLast(TIMEOUT));
		var pausedCheckpoint = newSaver().get(thread).orElseThrow();
		assertTrue(pausedCheckpoint.hasExternalFormat());
		assertFalse(pausedCheckpoint.runtimeData().toString().contains(sent));
		assertFalse(pausedCheckpoint.runtimeData().toString().contains(paused));
		assertEquals(2, objectCount());
		expireLeases();
		assertEquals(0, collectTwice(new CountingBlobStore().store));

		var blobs = new CountingBlobStore();
		var restarted = definition.compile(config(newSaver(), blobs));
		var result = restarted.stream(Map.of(), RunnableConfig.builder(thread).addHumanFeedback(interruption).build())
			.blockLast(TIMEOUT).state();
		assertEquals(List.of("resumed", "sibling"), result.value("results").orElseThrow());
		assertEquals(1, routes.get());
		assertEquals(1, siblings.get());
		if (!readPayload) {
			assertEquals(0, blobs.reads());
		}
		assertEquals(paused, result.value(LARGE).orElseThrow());
	}

	@Test
	void archivedHistoryKeepsItsVersionsAfterAThreadNameIsReused() throws Exception {
		var originalSaver = newSaver();
		var secondSaver = newSaver();
		var blobs = new CountingBlobStore();
		var definition = graph(true);
		var first = definition.compile(config(originalSaver, blobs));
		var thread = thread();
		first.stream(Map.of(LARGE, "archive-only"), thread).blockLast(TIMEOUT);
		var archived = originalSaver.release(thread);
		assertFalse(archived.checkpoints().isEmpty());
		String oldVersion = archived.checkpoints().iterator().next().externalValues().get(LARGE).get("version");
		definition.compile(config(secondSaver, new CountingBlobStore()))
			.stream(Map.of(LARGE, "new-active-thread"), thread).blockLast(TIMEOUT);
		expireLeases();
		assertEquals(0, collectTwice(blobs.store));
		assertTrue(blobs.store.get(oldVersion).length > 0);
		assertEquals(2, objectCount());
	}

	@Test
	void archiveTagIncludesAnInFlightCommitAndProtectsItsBlob() throws Exception {
		var writer = newSaver();
		var archiver = newSaver();
		var blobs = new CountingBlobStore();
		var thread = thread();
		var initial = externalCheckpoint("archive-base", -1);
		writer.putWithBlobs(thread, initial, blobs.store, Map.of("archive-base", new byte[] { 1 }), 1, null);
		var inFlight = replaceExternalValue(
				Checkpoint.builder().nodeId("before-archive").nextNodeId(END).state(Map.of()).build(), "archive-tail");
		var pool = Executors.newFixedThreadPool(2);
		try (var guard = dataSource.getConnection(); var statement = guard.createStatement()) {
			statement.execute("""
					CREATE FUNCTION test_hold_archive() RETURNS trigger LANGUAGE plpgsql AS $body$
					BEGIN
					    PERFORM pg_advisory_xact_lock(775021);
					    RETURN NEW;
					END
					$body$;
					CREATE TRIGGER test_hold_archive BEFORE INSERT ON GraphCheckpoint
					FOR EACH ROW WHEN (NEW.node_id = 'before-archive') EXECUTE FUNCTION test_hold_archive();
					SELECT pg_advisory_lock(775021)
					""");
			try {
				var write = pool.submit(() -> writer.putWithBlobs(thread, inFlight, blobs.store,
						Map.of("archive-tail", new byte[] { 2 }), 1, null));
				awaitBlockedLock(guard, """
						SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND objid = 775021 AND NOT granted
						""");
				var archive = pool.submit(() -> archiver.release(thread));
				try {
					awaitBlockedLock(guard, """
							SELECT 1 FROM pg_stat_activity
							WHERE wait_event_type = 'Lock' AND query LIKE 'SELECT pg_advisory_xact_lock%'
							""");
				}
				finally {
					statement.execute("SELECT pg_advisory_unlock(775021)");
				}
				write.get(10, TimeUnit.SECONDS);
				var archived = archive.get(10, TimeUnit.SECONDS).checkpoints();
				assertEquals(List.of(inFlight.getId(), initial.getId()), archived.stream().map(Checkpoint::getId).toList());
				assertEquals(List.of("archive-tail", "archive-base"), archived.stream()
					.map(cp -> cp.externalValues().get(LARGE).get("version")).toList());
				assertTrue(archiver.list(thread).isEmpty());
				expireLeases();
				assertEquals(0, collectTwice(blobs.store));
				assertEquals(2, objectCount());
			}
			finally {
				statement.execute("SELECT pg_advisory_unlock_all()");
				statement.execute("DROP TRIGGER IF EXISTS test_hold_archive ON GraphCheckpoint");
				statement.execute("DROP FUNCTION IF EXISTS test_hold_archive()");
			}
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void scheduledCollectionObservesBeforeDeletionAndArchivesRequireExplicitRetention() throws Exception {
		var saver = newSaver();
		var blobs = new CountingBlobStore();
		var graph = graph(false).compile(config(saver, blobs));
		var thread = thread();
		graph.invoke(Map.of(LARGE, "archived"), thread);
		expireLeases();
		var archivedView = graph.getState(thread);
		saver.release(thread);
		graph.invoke(Map.of(LARGE, "active"), thread);
		blobs.store.putIfAbsent("test-orphan", new byte[] { 29 });
		var interval = Duration.ofMillis(30);
		var job = blobs.store.scheduleGarbageCollection(interval, Duration.ZERO, 10);
		try {
			await(() -> blobs.meters.timer("spring.ai.alibaba.checkpoint.blob.gc", "result", "success").count() >= 2);
			assertEquals(3, objectCount());
			assertEquals(0, saver.pruneArchivedThreads(Duration.ofDays(1), 1));
			try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
					UPDATE GraphThread SET archived_at = clock_timestamp() - INTERVAL '2 days'
					WHERE thread_name = ? AND is_released
					""")) {
				statement.setString(1, thread.threadId().orElseThrow());
				assertEquals(1, statement.executeUpdate());
			}
			var retainedView = graph.getState(thread);
			assertEquals(1, saver.pruneArchivedThreads(Duration.ofDays(1), 1));
			assertEquals(0, saver.pruneArchivedThreads(Duration.ofDays(1), 1));
			assertEquals(3, objectCount());
			blobs.store.setDeletionEnabled(true);
			await(() -> blobs.meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted").count() == 1);
			assertEquals(2, objectCount());
			assertEquals("archived", archivedView.state().value(LARGE).orElseThrow());
			assertEquals("active", retainedView.state().value(LARGE).orElseThrow());
			expireLeases();
			await(() -> blobs.meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted").count() == 2);
			assertEquals(1, objectCount());
		}
		finally {
			job.dispose();
		}
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long end = System.nanoTime() + TIMEOUT.toNanos();
		while (!condition.getAsBoolean() && System.nanoTime() < end) {
			Thread.sleep(20);
		}
		assertTrue(condition.getAsBoolean());
	}

	@Test
	void latestAndPagedHistoryPinOnlyTheReturnedBodyVersions() throws Exception {
		var saver = newSaver();
		var writer = new CountingBlobStore();
		var graph = graph(false).compile(config(saver, writer));
		var thread = thread();
		graph.invoke(Map.of(LARGE, "first"), thread);
		var first = graph.getState(thread).config();
		graph.forkState(first, Map.of(LARGE, "second"), null);
		graph.forkState(first, Map.of(LARGE, "third"), null);
		expireLeases();
		writer.store.collectGarbage(Duration.ZERO, 100);

		var cold = new CountingBlobStore();
		var restarted = graph(false).compile(config(newSaver(), cold));
		var latest = restarted.lastStateOf(first).orElseThrow();
		assertEquals(1, livePinCount());
		var page = restarted.getStateHistoryPage(thread, null, 2);
		assertEquals(3, livePinCount());
		assertEquals(latest.config().checkPointId(), page.snapshots().get(0).config().checkPointId());
		assertTrue(page.nextBeforeSequence() != null);
		var tail = restarted.getStateHistoryPage(thread, page.nextBeforeSequence(), 100);
		assertEquals(0, cold.reads());
		assertTrue(tail.nextBeforeSequence() == null);
		var expected = restarted.getStateHistory(thread).stream().map(value -> value.config().checkPointId()).toList();
		var paged = new ArrayList<>(page.snapshots());
		paged.addAll(tail.snapshots());
		assertEquals(expected, paged.stream().map(value -> value.config().checkPointId()).toList());
		assertEquals("third", latest.state().value(LARGE).orElseThrow());
	}

	private int livePinCount() throws Exception {
		try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement("""
				SELECT count(*) FROM graph_checkpoint_blob_pin p JOIN graph_checkpoint_blob_lease l USING (lease_id)
				WHERE p.namespace = ? AND l.expires_at > clock_timestamp()
				""")) {
			statement.setString(1, namespace);
			try (var rows = statement.executeQuery()) {
				rows.next();
				return rows.getInt(1);
			}
		}
	}

	@Test
	void reducerDeltasReplayMessageEditsAndDeletesAfterWritesAreDisabled() throws Exception {
		var saver = newSaver();
		var writer = new CountingBlobStore();
		var old = userMessage("edit", "old");
		var edited = userMessage("edit", "edited");
		var removed = userMessage("discard", "remove this");
		var retained = userMessage("keep", "a".repeat(256 * 1024));
		var definition = new StateGraph(() -> Map.of("messages", new MessageIdStrategy()))
			.addNode("edit", (state, run) -> {
				if (state.value("edit").isEmpty()) {
					return completedFuture(Map.of());
				}
				assertEquals(3, state.<List<UserMessage>>value("messages").orElseThrow().size());
				return completedFuture(Map.of("messages", List.of(edited, new RemoveMessage("discard")),
						"edit", OverAllState.MARK_FOR_REMOVAL));
			})
			.addEdge(START, "edit").addEdge("edit", END);
		var enabled = definition.compile(deltaConfig(saver, writer, "messages"));
		var thread = thread();
		enabled.invoke(Map.of("messages", List.of(old, removed, retained)), thread);
		var before = enabled.getState(thread).config();
		long written = writer.writtenBytes();
		enabled.invoke(Map.of("edit", true), thread);
		var changed = enabled.getState(thread).config();
		var ref = saver.get(changed).orElseThrow().externalValues().get("messages");
		assertEquals("messages-by-id", ref.get("reducerId"));
		assertTrue(ref.containsKey("deltaParts"));
		assertTrue(writer.writtenBytes() > written && writer.writtenBytes() - written < 4096);

		var cold = new CountingBlobStore();
		var disabledSaver = newSaver();
		var disabled = definition.compile(CompileConfig.builder(config(disabledSaver, cold))
			.externalizeCheckpointKeys("messages").build());
		var restored = disabled.getState(changed);
		assertEquals(0, cold.reads());
		assertEquals(List.of(edited, retained), restored.state().value("messages").orElseThrow());
		assertEquals(2, cold.reads());
		assertEquals(List.of(old, removed, retained), disabled.getState(before).state().value("messages").orElseThrow());
		var next = disabled.forkState(changed, Map.of("messages", new RemoveMessage("edit")), null);
		assertFalse(disabledSaver.get(next).orElseThrow().externalValues().get("messages").containsKey("deltaParts"));
		assertEquals(List.of(retained), disabled.getState(next).state().value("messages").orElseThrow());
		assertEquals(List.of(edited, retained), disabled.getState(changed).state().value("messages").orElseThrow());
	}

	@Test
	void reducerDeltaForkKeepsEveryOrderedUpdateWhenItsSourcesArePruned() throws Exception {
		var saver = newSaver();
		var blobs = new CountingBlobStore();
		var definition = new StateGraph(() -> Map.of(LARGE, new AppendStrategy()))
			.addNode("finish", (state, run) -> completedFuture(Map.of()))
			.addEdge(START, "finish").addEdge("finish", END);
		var graph = definition.compile(deltaConfig(saver, blobs, LARGE));
		var thread = thread();
		graph.invoke(Map.of(LARGE, List.of("base")), thread);
		var base = graph.getState(thread).config();
		var left = graph.forkState(base, Map.of(LARGE, "repeat"), null);
		var right = graph.forkState(base, Map.of(LARGE, "other"), null);
		assertEquals(List.of("base", "other"), graph.getState(right).state().value(LARGE).orElseThrow());

		var retained = graph.forkState(RunnableConfig.builder(left).checkpointsNumRetained(1).build(),
				Map.of(LARGE, "repeat"), null);
		assertEquals(List.of(retained.checkPointId().orElseThrow()), saver.list(thread).stream().map(Checkpoint::getId).toList());
		var reference = saver.get(retained).orElseThrow().externalValues().get(LARGE);
		var parts = reference.get("deltaParts").split(",");
		assertEquals(2, parts.length);
		assertEquals(parts[0], parts[1]);
		expireLeases();
		assertEquals(1, collectTwice(blobs.store));
		assertEquals(2, objectCount());

		var cold = new CountingBlobStore();
		var restarted = definition.compile(deltaConfig(newSaver(), cold, LARGE));
		assertEquals(List.of("base", "repeat", "repeat"), restarted.getState(retained).state().value(LARGE).orElseThrow());
		saver.release(thread);
		expireLeases();
		assertEquals(0, collectTwice(blobs.store));
		assertEquals(2, objectCount());
	}

	@Test
	void failedPruningRollsBackTheNewDeltaAndAllowsARetry() throws Exception {
		var saver = newSaver();
		var blobs = new CountingBlobStore();
		var definition = new StateGraph(() -> Map.of(LARGE, new AppendStrategy()))
			.addNode("finish", (state, run) -> completedFuture(Map.of()))
			.addEdge(START, "finish").addEdge("finish", END);
		var graph = definition.compile(deltaConfig(saver, blobs, LARGE));
		var thread = thread();
		graph.invoke(Map.of(LARGE, List.of("base")), thread);
		var source = graph.getState(thread).config();
		var retainOne = RunnableConfig.builder(source).checkpointsNumRetained(1).build();
		try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
			statement.execute("""
					CREATE FUNCTION test_reject_delta_prune() RETURNS trigger LANGUAGE plpgsql AS $body$
					BEGIN
					    RAISE EXCEPTION 'injected delta prune failure';
					END
					$body$;
					CREATE TRIGGER test_reject_delta_prune BEFORE DELETE ON GraphCheckpoint
					FOR EACH ROW WHEN (OLD.checkpoint_id = '%s'::uuid) EXECUTE FUNCTION test_reject_delta_prune();
					""".formatted(source.checkPointId().orElseThrow()));
			try {
				var failure = assertThrows(SQLException.class, () -> graph.forkState(retainOne, Map.of(LARGE, "tail"), null));
				assertTrue(failure.getMessage().contains("injected delta prune failure"));
				assertEquals(source.checkPointId().orElseThrow(), saver.get(thread).orElseThrow().getId());
				assertEquals(1, objectCount());
				assertEquals(List.of("base"), graph.getState(source).state().value(LARGE).orElseThrow());
			}
			finally {
				statement.execute("DROP TRIGGER test_reject_delta_prune ON GraphCheckpoint");
				statement.execute("DROP FUNCTION test_reject_delta_prune()");
			}
		}
		var retried = graph.forkState(retainOne, Map.of(LARGE, "tail"), null);
		assertEquals(List.of("base", "tail"), graph.getState(retried).state().value(LARGE).orElseThrow());
		assertEquals(1, saver.list(thread).size());
	}

	@Test
	void parallelPauseOnlyCommitsReducerInputsWhenTheParentMergesThem() throws Exception {
		var saver = newSaver();
		var siblings = new AtomicInteger();
		var definition = new StateGraph(() -> Map.of("results", new AppendStrategy()))
			.addNode("route", node_async((state, run) -> MultiCommand.dispatch(
					List.of(new Send("worker"), new Send("sibling")), Map.of())),
					Map.of("worker", "worker", "sibling", "sibling"))
			.addNode("worker", (state, run) -> completedFuture(state.value("paused").isEmpty()
					? new NodePause(InterruptionMetadata.builder("worker", state).build()).withUpdates(Map.of("paused", true))
					: Map.of("results", "resumed")))
			.addNode("sibling", (state, run) -> {
				siblings.incrementAndGet();
				return completedFuture(Map.of("results", "sibling"));
			})
			.addEdge(START, "route").addEdge("worker", END).addEdge("sibling", END);
		var thread = thread();
		var graph = definition.compile(deltaConfig(saver, new CountingBlobStore(), "results"));
		var interruption = assertInstanceOf(InterruptionMetadata.class,
				graph.stream(Map.of("results", List.of("base")), thread).blockLast(TIMEOUT));
		var paused = graph.getState(thread).config();
		assertFalse(saver.get(paused).orElseThrow().externalValues().get("results").containsKey("deltaParts"));
		assertEquals(List.of("base"), graph.getState(paused).state().value("results").orElseThrow());

		var restarted = definition.compile(deltaConfig(newSaver(), new CountingBlobStore(), "results"));
		restarted.stream(Map.of(), RunnableConfig.builder(thread).addHumanFeedback(interruption).build()).blockLast(TIMEOUT);
		assertEquals(1, siblings.get());
		assertTrue(saver.get(thread).orElseThrow().externalValues().get("results").containsKey("deltaParts"));
		var cold = definition.compile(deltaConfig(newSaver(), new CountingBlobStore(), "results"));
		assertEquals(List.of("base", "resumed", "sibling"), cold.getState(thread).state().value("results").orElseThrow());
		assertEquals(List.of("base"), cold.getState(paused).state().value("results").orElseThrow());
	}

	@Test
	void anyOfRecordsOnlyTheSelectedBranchInTheDelta() throws Exception {
		var saver = newSaver();
		var definition = new StateGraph(() -> Map.of(LARGE, new AppendStrategy()))
			.addNode("loser", (state, run) -> new CompletableFuture<>())
			.addNode("winner", (state, run) -> completedFuture(Map.of(LARGE, "winner")))
			.addEdge(START, "loser").addEdge(START, "winner")
			.addEdge("loser", END).addEdge("winner", END);
		var thread = RunnableConfig.builder(thread()).defaultParallelAggregationStrategy(NodeAggregationStrategy.ANY_OF).build();
		definition.compile(deltaConfig(saver, new CountingBlobStore(), LARGE))
			.stream(Map.of(LARGE, List.of("base")), thread).blockLast(TIMEOUT);
		assertTrue(saver.get(thread).orElseThrow().externalValues().get(LARGE).containsKey("deltaParts"));
		var restarted = definition.compile(deltaConfig(newSaver(), new CountingBlobStore(), LARGE));
		assertEquals(List.of("base", "winner"), restarted.getState(thread).state().value(LARGE).orElseThrow());
	}

	@Test
	void mutableNodeAccessUsesANewBaselineForInPlaceChanges() throws Exception {
		var saver = newSaver();
		var definition = new StateGraph(() -> Map.of(LARGE, new AppendStrategy()))
			.addNode("edit", (state, run) -> {
				state.<List<String>>value(LARGE).orElseThrow().add("in place");
				return completedFuture(Map.of(LARGE, "returned"));
			})
			.addEdge(START, "edit").addEdge("edit", END);
		var thread = thread();
		var graph = definition.compile(CompileConfig.builder(deltaConfig(saver, new CountingBlobStore(), LARGE))
			.interruptBefore("edit").build());
		graph.stream(Map.of(LARGE, List.of("base")), thread).blockLast(TIMEOUT);
		var base = graph.getState(thread).config();
		var resumed = definition.compile(deltaConfig(newSaver(), new CountingBlobStore(), LARGE));
		resumed.stream(Map.of(), thread.withResume()).blockLast(TIMEOUT);
		assertFalse(saver.get(thread).orElseThrow().externalValues().get(LARGE).containsKey("deltaParts"));
		assertEquals(List.of("base", "in place", "returned"), resumed.getState(thread).state().value(LARGE).orElseThrow());
		assertEquals(List.of("base"), resumed.getState(base).state().value(LARGE).orElseThrow());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void aTenMegabyteDeltaBaselineStaysUnreadOnColdResume(boolean untracked) throws Exception {
		var saver = newSaver();
		var definition = new StateGraph(() -> Map.of(LARGE, new AppendStrategy()))
			.addNode("append", (state, run) -> completedFuture(Map.of(LARGE, "tail")))
			.addNode("finish", (state, run) -> completedFuture(Map.of("done", true)))
			.addEdge(START, "append").addEdge("append", "finish").addEdge("finish", END);
		var thread = thread();
		var base = "a".repeat(10 * 1024 * 1024);
		var writerConfig = CompileConfig.builder(deltaConfig(saver, new CountingBlobStore(), LARGE)).interruptBefore("finish");
		String temporary = UntrackedCheckpointTest.TEMPORARY;
		if (untracked) {
			writerConfig.untrackedCheckpointKeys(temporary);
		}
		var writer = definition.compile(writerConfig.build());
		var input = untracked ? Map.of(LARGE, List.of(base), temporary, new UntrackedCheckpointTest.RuntimeValue())
				: Map.<String, Object>of(LARGE, List.of(base));
		writer.stream(input, thread).blockLast(TIMEOUT);
		var paused = writer.getState(thread).config();
		var ref = saver.get(paused).orElseThrow().externalValues().get(LARGE);
		assertTrue(ref.containsKey("deltaParts"));

		var cold = new CountingBlobStore();
		var readerConfig = CompileConfig.builder(deltaConfig(newSaver(), cold, LARGE));
		if (untracked) {
			readerConfig.untrackedCheckpointKeys(temporary);
		}
		var restarted = definition.compile(readerConfig.build());
		var result = restarted.stream(Map.of(), thread.withResume()).blockLast(TIMEOUT).state();
		assertEquals(true, result.value("done").orElseThrow());
		assertTrue(result.data().containsKey(LARGE));
		assertFalse(result.data().containsKey(temporary));
		assertEquals(0, cold.reads());
		assertEquals(0, cold.writtenBytes());
		assertEquals(ref, saver.get(thread).orElseThrow().externalValues().get(LARGE));
		assertEquals(List.of(base, "tail"), restarted.getState(thread).state().value(LARGE).orElseThrow());
		assertEquals(2, cold.reads());
	}

	@Test
	void customReducerUsesTheSameOrderedInputsForLiveStateAndReplay() throws Exception {
		var reducer = new CheckpointDeltaReducer() {
			@Override
			public String checkpointReducerId() {
				return "test-counter";
			}

			@Override
			public Object apply(Object previous, Object input) {
				return (previous == null ? 0 : (Integer) previous) + (Integer) input;
			}
		};
		var definition = new StateGraph(() -> Map.of("total", reducer))
			.addNode("increment", (state, run) -> completedFuture(Map.of("total", 3)))
			.addEdge(START, "increment").addEdge("increment", END);
		var thread = thread();
		var saver = newSaver();
		var graph = definition.compile(deltaConfig(saver, new CountingBlobStore(), "total"));
		graph.invoke(Map.of("total", 2), thread);
		assertEquals("custom/test-counter", saver.get(thread).orElseThrow().externalValues().get("total").get("reducerId"));
		var original = graph.getState(thread).config();
		for (int part = 2; part <= 8; part++) {
			graph.invoke(Map.of(), thread);
			var ref = saver.get(thread).orElseThrow().externalValues().get("total");
			assertEquals(part, ref.get("deltaParts").split(",").length);
		}
		graph.invoke(Map.of(), thread);
		assertFalse(saver.get(thread).orElseThrow().externalValues().get("total").containsKey("deltaParts"));
		var off = new StateGraph(() -> Map.of("total", new ReplaceStrategy()))
			.addEdge(START, END)
			.compile(CompileConfig.builder(config(newSaver(), new CountingBlobStore()))
				.externalizeCheckpointKeys("total").registerCheckpointDeltaReader(reducer).build());
		assertEquals(5, off.getState(original).state().value("total").orElseThrow());
		assertEquals(29, off.getState(thread).state().value("total").orElseThrow());
	}

	private static UserMessage userMessage(String id, String text) {
		return UserMessage.builder().text(text).metadata(Map.of(MESSAGE_ID, id)).build();
	}

	private CompileConfig deltaConfig(PostgresSaver saver, CountingBlobStore blobs, String key) {
		return CompileConfig.builder(config(saver, blobs)).externalizeCheckpointKeys(key).checkpointDeltaKeys(key).build();
	}

	@Test
	void appendPilotWritesOnlyTheTailAndPreservesForksAndArchiveDependencies() throws Exception {
		var saver = newSaver();
		var blobs = new CountingBlobStore();
		var definition = new StateGraph(() -> Map.of(LARGE, new AppendStrategy()))
			.addNode("finish", (state, run) -> completedFuture(Map.of("done", true)))
			.addEdge(START, "finish").addEdge("finish", END);
		var graph = definition.compile(CompileConfig.builder(config(saver, blobs)).checkpointAppendDeltaKeys(LARGE).build());
		var thread = thread();
		var base = "a".repeat(256 * 1024);
		graph.invoke(Map.of(LARGE, List.of(base)), thread);
		var original = graph.getState(thread).config();
		long before = blobs.writtenBytes();
		var fork = graph.forkState(original, Map.of(LARGE, List.of("tail")), null);
		assertTrue(blobs.writtenBytes() > before && blobs.writtenBytes() - before < 1024);
		var reference = saver.get(fork).orElseThrow().externalValues().get(LARGE);
		assertTrue(reference.containsKey("appendParts"));
		var reset = graph.forkState(fork, Map.of(LARGE, new ReplaceAllWith<>(List.of("reset"))), null);
		assertFalse(saver.get(reset).orElseThrow().externalValues().get(LARGE).containsKey("appendParts"));

		var cold = new CountingBlobStore();
		var restarted = definition.compile(config(newSaver(), cold));
		var unopened = restarted.getState(fork);
		assertEquals(0, cold.reads());
		assertEquals(List.of(base, "tail"), unopened.state().value(LARGE).orElseThrow());
		assertEquals(2, cold.reads());
		assertEquals(List.of(base), restarted.getState(original).state().value(LARGE).orElseThrow());
		assertEquals(List.of("reset"), restarted.getState(reset).state().value(LARGE).orElseThrow());
		saver.release(thread);
		expireLeases();
		assertEquals(0, collectTwice(blobs.store));
		assertTrue(blobs.store.get(reference.get("version")).length > 0);
		assertTrue(blobs.store.get(reference.get("appendParts")).length > 0);
	}

	@Test
	void appendPilotCompactsABoundedChainDuringOrdinaryGraphExecution() throws Exception {
		var saver = newSaver();
		var blobs = new CountingBlobStore();
		var definition = new StateGraph(() -> Map.of(LARGE, new AppendStrategy()))
			.addNode("append", (state, run) -> completedFuture(Map.of(LARGE, state.value("tail").orElseThrow())))
			.addEdge(START, "append").addEdge("append", END);
		var graph = definition.compile(CompileConfig.builder(config(saver, blobs)).checkpointAppendDeltaKeys(LARGE).build());
		var thread = thread();
		var expected = new ArrayList<String>();
		for (int index = 0; index <= 8; index++) {
			String tail = "tail-" + index;
			expected.add(tail);
			graph.invoke(Map.of("tail", tail), thread);
			var reference = saver.get(thread).orElseThrow().externalValues().get(LARGE);
			assertEquals(index, reference.containsKey("appendParts") ? reference.get("appendParts").split(",").length : 0);
		}
		expected.add("compacted");
		graph.invoke(Map.of("tail", "compacted"), thread);
		assertFalse(saver.get(thread).orElseThrow().externalValues().get(LARGE).containsKey("appendParts"));
		var cold = new CountingBlobStore();
		var restarted = definition.compile(config(newSaver(), cold));
		var snapshot = restarted.lastStateOf(thread).orElseThrow();
		assertEquals(0, cold.reads());
		assertEquals(expected, snapshot.state().value(LARGE).orElseThrow());
		assertEquals(1, cold.reads());
	}

	@Test
	void overwritingOrPruningKeepsAnAlreadyReturnedViewUntilItsLeaseExpires() throws Exception {
		var blobs = new CountingBlobStore();
		var definition = graph(true);
		var first = definition.compile(config(newSaver(), blobs));
		var second = definition.compile(config(newSaver(), new CountingBlobStore()));
		var thread = RunnableConfig.builder(thread()).checkpointsNumRetained(1).build();
		first.stream(Map.of(LARGE, "old"), thread).blockLast(TIMEOUT);
		var view = first.getState(thread);
		second.updateState(view.config(), Map.of(LARGE, "new"));
		assertEquals(0, collectTwice(blobs.store));
		assertEquals("old", view.state().value(LARGE).orElseThrow());
		var unopened = first.getState(thread);
		second.updateState(unopened.config(), Map.of(LARGE, "third"));
		expireLeases();
		assertEquals(2, collectTwice(blobs.store));
		assertEquals(1, objectCount());
		assertThrows(IllegalStateException.class, () -> unopened.state().value(LARGE));
		assertEquals("third", second.getState(thread).state().value(LARGE).orElseThrow());
	}

	@Test
	void simultaneousWritersDeduplicateAndStaleOverwriteRollsBackItsBlob() throws Exception {
		var firstSaver = newSaver();
		var secondSaver = newSaver();
		var first = new CountingBlobStore();
		var second = new CountingBlobStore();
		var thread1 = thread();
		var start = new CountDownLatch(1);
		var pool = Executors.newFixedThreadPool(2);
		try {
			var write1 = pool.submit(() -> {
				start.await();
				return firstSaver.putWithBlobs(thread1, externalCheckpoint("shared", -1), first.store,
						Map.of("shared", new byte[] { 1, 2 }), 2, null);
			});
			var write2 = pool.submit(() -> {
				start.await();
				return secondSaver.putWithBlobs(thread1, externalCheckpoint("shared", -1), second.store,
						Map.of("shared", new byte[] { 1, 2 }), 2, null);
			});
			start.countDown();
			var stored = write1.get(10, TimeUnit.SECONDS);
			write2.get(10, TimeUnit.SECONDS);
			assertEquals(1, objectCount());
			assertEquals(2, firstSaver.list(thread1).size());
			assertEquals(2, first.writtenBytes() + second.writtenBytes());

			var before = firstSaver.getPinned(stored, first.store, null).orElseThrow();
			var stale = secondSaver.getPinned(stored, second.store, null).orElseThrow();
			firstSaver.putWithBlobs(stored, replaceExternalValue(before, "next"),
					first.store, Map.of("next", new byte[] { 3 }), 1, null);
			assertThrows(IllegalStateException.class, () -> secondSaver.putWithBlobs(stored,
					replaceExternalValue(stale, "stale"), second.store,
					Map.of("stale", new byte[] { 4 }), 1, null));
			assertEquals("next", secondSaver.get(stored).orElseThrow().externalValues().get(LARGE).get("version"));
			assertEquals(2, objectCount());
			expireLeases();
			assertEquals(0, collectTwice(first.store));
		}
		finally {
			pool.shutdownNow();
		}
	}

	@Test
	void collectionIsObserveOnlyUntilEnabledAndSkipsLockedBlobRows() throws Exception {
		var saver = new DelegatingSaver(newSaver());
		var blobs = new CountingBlobStore();
		var collector = saver.checkpointStorage(blobs.store).garbageCollector().orElseThrow();
		blobs.store.putIfAbsent("orphan", new byte[] { 7, 8 });
		var report = collector.collectGarbage(Duration.ZERO, 10);
		assertFalse(report.deletionEnabled());
		assertEquals(1, report.candidates());
		assertEquals(2, report.candidateBytes());
		assertEquals(0, collector.collectGarbage(Duration.ZERO, 10).deleted());
		collector.setDeletionEnabled(true);
		assertThrows(SQLException.class, () -> insertBareState(thread()));
		try (var connection = dataSource.getConnection();
				var lock = connection.prepareStatement(
						"SELECT 1 FROM graph_checkpoint_blob WHERE namespace = ? AND version = 'orphan' FOR KEY SHARE")) {
			connection.setAutoCommit(false);
			lock.setString(1, namespace);
			try (var rows = lock.executeQuery()) {
				assertTrue(rows.next());
			}
			assertEquals(0, collector.collectGarbage(Duration.ZERO, 10).deleted());
			connection.commit();
		}
		assertEquals(1, collector.collectGarbage(Duration.ZERO, 10).deleted());
		assertEquals(2, blobs.meters.counter("spring.ai.alibaba.checkpoint.blob.gc.deleted.bytes").count());
		assertEquals(0, objectCount());
	}

	@Test
	void collectorAndActualSaverCommitCannotDeleteAConcurrentReference() throws Exception {
		var saver = newSaver();
		var writer = new CountingBlobStore();
		var collector = new CountingBlobStore();
		writer.store.putIfAbsent("reused", new byte[] { 1 });
		collector.store.collectGarbage(Duration.ZERO, 10);
		collector.store.setDeletionEnabled(true);
		var pool = Executors.newSingleThreadExecutor();
		try (var guard = dataSource.getConnection(); var statement = guard.createStatement()) {
			statement.execute("""
					CREATE FUNCTION test_hold_checkpoint_write() RETURNS trigger LANGUAGE plpgsql AS $body$
					BEGIN
					    PERFORM pg_advisory_xact_lock(554411);
					    RETURN NEW;
					END
					$body$;
					CREATE TRIGGER test_hold_checkpoint_write BEFORE INSERT ON GraphCheckpoint
					FOR EACH ROW WHEN (NEW.node_id = 'hold-gc-write') EXECUTE FUNCTION test_hold_checkpoint_write();
					""");
			statement.execute("SELECT pg_advisory_lock(554411)");
			var thread = thread();
			var blockedWrite = pool.submit(() -> {
				var checkpoint = Checkpoint.builder().nodeId("hold-gc-write").nextNodeId(END).state(Map.of()).build()
					.withStoredState(Map.of(), Map.of(),
							Map.of(LARGE, Map.of("namespace", namespace, "version", "reused", "codec", "bytes-v1")), true);
				return saver.putWithBlobs(thread, checkpoint, writer.store, Map.of(), 0, null);
			});
			try {
				awaitBlockedLock(guard, """
						SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND objid = 554411 AND NOT granted
						""");
				assertEquals(0, collector.store.collectGarbage(Duration.ZERO, 10).deleted());
			}
			finally {
				statement.execute("SELECT pg_advisory_unlock(554411)");
			}
			try {
				var stored = blockedWrite.get(10, TimeUnit.SECONDS);
				assertEquals("reused", saver.get(stored).orElseThrow().externalValues().get(LARGE).get("version"));
				assertEquals(0, collector.store.collectGarbage(Duration.ZERO, 10).candidates());
				assertEquals(1, objectCount());
			}
			finally {
				statement.execute("DROP TRIGGER IF EXISTS test_hold_checkpoint_write ON GraphCheckpoint");
				statement.execute("DROP FUNCTION IF EXISTS test_hold_checkpoint_write()");
			}
		}
		finally {
			pool.shutdownNow();
		}
	}

	private static void awaitBlockedLock(Connection connection, String query) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
		try (var statement = connection.prepareStatement(query)) {
			while (System.nanoTime() < deadline) {
				try (var rows = statement.executeQuery()) {
					if (rows.next()) {
						return;
					}
				}
				Thread.sleep(20);
			}
		}
		throw new AssertionError("Expected a blocked PostgreSQL lock");
	}

	private Checkpoint externalCheckpoint(String version, long revision) {
		return replaceExternalValue(Checkpoint.builder().nodeId(START).nextNodeId(END).state(Map.of()).build()
			.withStorageMetadata(revision, null), version);
	}

	private Checkpoint replaceExternalValue(Checkpoint checkpoint, String version) {
		return checkpoint.withStoredState(Map.of(), Map.of(),
				Map.of(LARGE, Map.of("namespace", namespace, "version", version, "codec", "bytes-v1")), true);
	}

	private long collectTwice(PostgresCheckpointBlobStore store) {
		store.setDeletionEnabled(true);
		return store.collectGarbage(Duration.ZERO, 100).deleted()
			+ store.collectGarbage(Duration.ZERO, 100).deleted();
	}

	private void expireLeases() throws Exception {
		try (var connection = dataSource.getConnection();
				var expire = connection.prepareStatement(
						"UPDATE graph_checkpoint_blob_lease SET expires_at = clock_timestamp() WHERE namespace = ?")) {
			expire.setString(1, namespace);
			expire.executeUpdate();
		}
	}

	private static StateGraph graph(boolean prepare) throws Exception {
		var graph = new StateGraph(() -> Map.of(LARGE, new ReplaceStrategy(), "read", new ReplaceStrategy()))
			.addNode("finish", (state, run) -> completedFuture(state.<Boolean>value("read").orElse(false)
					? Map.of("observed", state.value(LARGE).orElseThrow()) : Map.of("done", true)))
			.addEdge("finish", END);
		return prepare ? graph.addNode("prepare", (state, run) -> completedFuture(Map.of()))
			.addEdge(START, "prepare").addEdge("prepare", "finish") : graph.addEdge(START, "finish");
	}

	private CompileConfig config(BaseCheckpointSaver saver, CountingBlobStore blobs, String... interruptsBefore) {
		return CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build())
			.taskCheckpoints(true).checkpointBlobStore(blobs.store).externalizeCheckpointKeys(LARGE)
			.interruptBefore(interruptsBefore).build();
	}

	/** Exercises the saver capability without exposing the concrete saver type to the graph. */
	private record DelegatingSaver(ManagedCheckpointSaver delegate) implements ManagedCheckpointSaver {

		@Override
		public CheckpointStorage checkpointStorage(CheckpointBlobStore blobStore) {
			return delegate.checkpointStorage(blobStore);
		}

		@Override
		public Object executionScope() {
			return delegate.executionScope();
		}

		@Override
		public ExecutionLease acquireExecutionLease(RunnableConfig config) throws Exception {
			return delegate.acquireExecutionLease(config);
		}

		@Override
		public Collection<Checkpoint> list(RunnableConfig config) {
			return delegate.list(config);
		}

		@Override
		public Optional<Checkpoint> get(RunnableConfig config) {
			return delegate.get(config);
		}

		@Override
		public RunnableConfig put(RunnableConfig config, Checkpoint checkpoint) throws Exception {
			return delegate.put(config, checkpoint);
		}

		@Override
		public Tag release(RunnableConfig config) throws Exception {
			return delegate.release(config);
		}

	}

	private PostgresSaver newSaver() throws Exception {
		return PostgresSaver.builder().datasource(dataSource).createTables(true).build();
	}

	private static RunnableConfig thread() {
		return RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build();
	}

	private int objectCount() throws Exception {
		try (var connection = dataSource.getConnection();
				var statement = connection.prepareStatement("SELECT count(*) FROM graph_checkpoint_blob WHERE namespace = ?")) {
			statement.setString(1, namespace);
			try (var rows = statement.executeQuery()) {
				rows.next();
				return rows.getInt(1);
			}
		}
	}

	private final class CountingBlobStore {

		private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

		private final PostgresCheckpointBlobStore store =
			new PostgresCheckpointBlobStore(dataSource, namespace, meters, Duration.ofMinutes(5));

		long reads() {
			return meters.find("spring.ai.alibaba.checkpoint.blob.read").timers().stream()
				.mapToLong(timer -> timer.count()).sum();
		}

		long writtenBytes() {
			return (long) meters.counter("spring.ai.alibaba.checkpoint.blob.inserted.bytes").count();
		}

	}

}
