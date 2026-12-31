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
package com.alibaba.cloud.ai.graph.checkpoint.savers.mongo;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.PublishedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.ChildCheckpoint;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.state.RemoveMessage;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.utility.DockerImageName;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.mongo.MongoReplicaSetTestSupport.awaitPrimary;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.mongo.MongoReplicaSetTestSupport.replicaUri;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfDockerAvailable
@EnabledIf("isCI")
class MongoCheckpointStorageTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(35);
	private static final String LARGE = "large";
	private static final String NAMESPACE = "checkpoint-test";

	private static GenericContainer<?> mongo;
	private static MongoClient client;
	private static String uri;

	private String databaseName;
	private MongoDatabase db;

	static boolean isCI() {
		return "true".equalsIgnoreCase(System.getProperty("CI", System.getenv("CI")));
	}

	@BeforeAll
	static void setup() throws Exception {
		uri = System.getenv("SAA_MONGO_CHECKPOINT_TEST_URI");
		if (uri == null) {
			mongo = new GenericContainer<>(DockerImageName.parse("mongo:7.0")).withExposedPorts(27017)
				.withCommand("mongod", "--replSet", "rs0", "--bind_ip_all");
			mongo.start();
			var result = mongo.execInContainer("mongosh", "--quiet", "--eval",
					"rs.initiate({_id:'rs0',members:[{_id:0,host:'localhost:27017'}]})");
			assertEquals(0, result.getExitCode(), result.getStderr());
			uri = replicaUri(mongo.getHost(), mongo.getMappedPort(27017));
		}
		client = MongoClients.create(uri);
		awaitPrimary(List.of(client), null, TIMEOUT);
	}

	@AfterAll
	static void shutdown() {
		if (client != null) {
			client.close();
		}
		if (mongo != null) {
			mongo.close();
		}
	}

	@BeforeEach
	void newDatabase() {
		databaseName = "saa_checkpoint_" + UUID.randomUUID().toString().replace("-", "");
		db = client.getDatabase(databaseName);
	}

	@AfterEach
	void dropDatabase() {
		db.drop();
	}

	@Test
	void freshNamespaceDefaultsToManaged() {
		assertTrue(MongoSaver.builder().client(client).databaseName(databaseName).build().managedCheckpointsEnabled());
		assertTrue(MongoSaver.builder().client(client).databaseName(databaseName).build().managedCheckpointsEnabled());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void plainPutAllowsStaleAppend(boolean managed) throws Exception {
		try (var other = MongoClients.create(uri)) {
			var first = saver(client, managed);
			var second = saver(other, managed);
			var run = thread("stale");
			var initial = checkpoint("initial");
			first.put(run, initial);
			assertEquals(initial.getId(), first.get(run).orElseThrow().getId());
			assertEquals(initial.getId(), second.get(run).orElseThrow().getId());
			var winner = checkpoint("first-turn");
			var stale = checkpoint("second-turn");
			first.put(run, winner);
			second.put(run, stale);
			assertEquals(List.of(stale.getId(), winner.getId(), initial.getId()),
					first.list(run).stream().map(Checkpoint::getId).toList());
		}
	}

	private MongoSaver saver(MongoClient connection, boolean managed) {
		return MongoSaver.builder().client(connection).databaseName(databaseName).managedCheckpoints(managed).build();
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestRejectsStaleAppendAcrossClients(boolean managed) throws Exception {
		try (var other = MongoClients.create(uri)) {
			var first = saver(client, managed);
			var second = saver(other, managed);
			var run = thread("conditional");
			var initial = checkpoint("initial");
			first.put(run, initial);
			var base = first.get(run).orElseThrow().getId();
			assertEquals(base, second.get(run).orElseThrow().getId());
			var winner = checkpoint("winner");
			var result = first.putIfLatest(run, base, winner);
			assertEquals(winner.getId(), result.checkPointId().orElseThrow());
			assertThrows(IllegalStateException.class, () -> second.putIfLatest(run, base, checkpoint("stale")));
			assertEquals(List.of(winner.getId(), initial.getId()),
					second.list(run).stream().map(Checkpoint::getId).toList());
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestChecksActiveHistoryAndIgnoresSelectors(boolean managed) throws Exception {
		var writer = saver(client, managed);
		var run = thread("generation");
		assertThrows(IllegalStateException.class, () -> writer.putIfLatest(run, "missing", checkpoint("stale")));
		assertEquals(0, count(managed ? "managed_checkpoint_threads" : "thread_meta"));
		var initial = checkpoint("initial");
		var selected = writer.putIfLatest(run, null, initial);
		assertThrows(IllegalStateException.class, () -> writer.putIfLatest(run, null, checkpoint("second")));
		var next = checkpoint("next");
		writer.putIfLatest(selected, initial.getId(), next);
		assertEquals(List.of(next.getId(), initial.getId()), writer.list(run).stream().map(Checkpoint::getId).toList());
		writer.release(run);
		assertThrows(IllegalStateException.class, () -> writer.putIfLatest(run, next.getId(), checkpoint("stale")));
		assertTrue(writer.get(run).isEmpty());
		var reopened = checkpoint("reopened");
		writer.putIfLatest(run, null, reopened);
		assertEquals(List.of(reopened.getId()), writer.list(run).stream().map(Checkpoint::getId).toList());
	}

	@ParameterizedTest
	@CsvSource({ "true, true", "true, false", "false, true", "false, false" })
	void putIfLatestAllowsOneConcurrentWriter(boolean managed, boolean empty) throws Exception {
		try (var other = MongoClients.create(uri)) {
			var first = saver(client, managed);
			var second = saver(other, managed);
			var run = thread("race");
			var initial = checkpoint("initial");
			if (!empty) {
				first.put(run, initial);
			}
			var base = empty ? null : initial.getId();
			var ready = new CountDownLatch(2);
			var a = CompletableFuture.supplyAsync(() -> tryAppend(first, run, base, ready));
			var b = CompletableFuture.supplyAsync(() -> tryAppend(second, run, base, ready));
			CompletableFuture.allOf(a, b).get(30, TimeUnit.SECONDS);
			assertTrue((a.join() == null) != (b.join() == null), "Exactly one append should succeed");
			var winner = a.join() != null ? a.join() : b.join();
			assertEquals(empty ? List.of(winner) : List.of(winner, base),
					second.list(run).stream().map(Checkpoint::getId).toList());
		}
	}

	private static String tryAppend(MongoSaver saver, RunnableConfig run, String base, CountDownLatch ready) {
		try {
			assertEquals(base, saver.get(run).map(Checkpoint::getId).orElse(null));
			ready.countDown();
			await(ready);
			return saver.putIfLatest(run, base, checkpoint("writer")).checkPointId().orElseThrow();
		}
		catch (IllegalStateException conflict) {
			assertTrue(conflict.getMessage().startsWith("checkpoint append rejected:"), conflict::getMessage);
			return null;
		}
		catch (Exception e) {
			throw new AssertionError(e);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestRequiresTheCurrentExecutionLease(boolean managed) throws Exception {
		var writer = saver(client, managed);
		var run = thread("lease");
		var initial = checkpoint("initial");
		var next = checkpoint("next");
		writer.put(run, initial);
		RunnableConfig expired;
		try (var lease = writer.acquireExecutionLease(run)) {
			assertThrows(IllegalStateException.class,
					() -> writer.putIfLatest(run, initial.getId(), checkpoint("unleased")));
			expired = lease.configure(run);
			writer.putIfLatest(expired, initial.getId(), next);
		}
		assertThrows(IllegalStateException.class, () -> writer.putIfLatest(expired, next.getId(), checkpoint("expired")));
		assertEquals(next.getId(), writer.get(run).orElseThrow().getId());
	}

	@Test
	void legacyConditionalAppendRechecksTheBaseAfterConcurrentRelease() throws Exception {
		var writer = saver(client, false);
		var run = thread("release-race");
		var initial = checkpoint("initial");
		writer.put(run, initial);
		var ready = new CountDownLatch(1);
		var released = new CountDownLatch(1);
		var attempts = new AtomicInteger();
		try (var other = monitored(new CommandListener() {
			@Override
			public void commandStarted(CommandStartedEvent event) {
				if ("findAndModify".equals(event.getCommandName())
						&& "thread_meta".equals(event.getCommand().getString("findAndModify").getValue())
						&& attempts.incrementAndGet() == 1) {
					// The lease write has already established this transaction's snapshot.
					ready.countDown();
					await(released);
				}
			}
		})) {
			var paused = saver(other, false);
			var conflict = CompletableFuture.supplyAsync(() -> assertThrows(IllegalStateException.class,
					() -> paused.putIfLatest(run, initial.getId(), checkpoint("stale"))));
			try {
				await(ready);
				var tag = writer.release(run);
				assertEquals(List.of(initial.getId()), tag.checkpoints().stream().map(Checkpoint::getId).toList());
			}
			finally {
				released.countDown();
			}
			var error = conflict.get(30, TimeUnit.SECONDS);
			assertTrue(error.getMessage().startsWith("checkpoint append rejected:"), error::getMessage);
			assertTrue(attempts.get() > 1);
			assertTrue(writer.get(run).isEmpty());
			assertEquals(1, count("checkpoint_collection"));
		}
	}

	@Test
	void conditionalAppendChecksImportedHistoryInTheSameTransaction() throws Exception {
		var run = thread("import");
		var legacy = saver(client, false);
		var initial = checkpoint("initial");
		legacy.put(run, initial);
		legacy.activateManagedCheckpointWrites();
		var managed = saver(client);
		assertThrows(IllegalStateException.class, () -> managed.putIfLatest(run, null, checkpoint("stale")));
		assertEquals(0, count(MongoCheckpointDatabase.RECORDS));
		var next = checkpoint("next");
		managed.putIfLatest(run, initial.getId(), next);
		assertEquals(List.of(next.getId(), initial.getId()), managed.list(run).stream().map(Checkpoint::getId).toList());
	}

	@Test
	void publishedMongoBinarySharesProgressBeforeAndIsIsolatedAfterCutover() throws Exception {
		try (var published = new PublishedCheckpointSaver()) {
			MongoClient scoped = (MongoClient) Proxy.newProxyInstance(MongoClient.class.getClassLoader(),
					new Class<?>[] { MongoClient.class }, (proxy, method, args) -> {
						if (method.getName().equals("getDatabase")) {
							return db;
						}
						try {
							return method.invoke(client, args);
						}
						catch (InvocationTargetException ex) {
							throw ex.getCause();
						}
					});
			var builder = published.builder("mongo.MongoSaver");
			published.configure(builder, "client", MongoClient.class, scoped);
			var old = published.build(builder);
			var run = thread("bridge");
			published.write(old, "bridge", Map.of("marker", "initial old write"));

			var bridge = MongoSaver.builder().client(client).databaseName(databaseName).build();
			assertFalse(bridge.managedCheckpointsEnabled());
			assertEquals("initial old write", bridge.get(run).orElseThrow().getState().get("marker"));
			bridge.put(run, checkpoint("bridge"));
			var rollback = published.build(builder);
			assertEquals("bridge", published.read(rollback, "bridge", "marker"));
			published.write(rollback, "bridge", Map.of("marker", "rollback"));

			bridge.activateManagedCheckpointWrites();
			published.write(old, "bridge", Map.of("marker", "late old write"));
			assertThrows(IllegalStateException.class, () -> bridge.put(run, checkpoint("stale bridge")));
			var managed = MongoSaver.builder().client(client).databaseName(databaseName).build();
			assertTrue(managed.managedCheckpointsEnabled());
			assertEquals("rollback", managed.get(run).orElseThrow().getState().get("marker"));
			managed.put(run, checkpoint("managed"));
			assertEquals("managed", managed.get(run).orElseThrow().getState().get("marker"));
			assertEquals("late old write", published.read(rollback, "bridge", "marker"));
		}
	}

	@Test
	void restoresPublishedBareStateAndImportsHistoryWithoutRewritingTheLegacyDocuments() throws Exception {
		var thread = thread("legacy");
		String first = UUID.randomUUID().toString();
		String second = UUID.randomUUID().toString();
		String generation = UUID.randomUUID().toString();
		String stored = insertBareHistory(first, second, generation);
		var legacy = MongoSaver.builder().client(client).databaseName(databaseName).build();
		assertEquals(second, legacy.get(thread).orElseThrow().getId());
		legacy.activateManagedCheckpointWrites();

		var saver = saver(client);
		var blobStore = store(client, new SimpleMeterRegistry());
		var graph = graph().compile(config(saver, blobStore));
		var original = graph.getState(thread);
		assertEquals(second, original.config().checkPointId().orElseThrow());
		assertEquals("checkpoint-v1", original.state().value("__spring_ai_alibaba_checkpoint_format__").orElseThrow());
		assertEquals("before", graph.stream(Map.of(), thread.withResume()).blockLast(TIMEOUT)
			.state().value("observed").orElseThrow());
		assertTrue(saver.get(thread).orElseThrow().hasExternalFormat());
		assertEquals(stored, db.getCollection("checkpoint_collection")
			.find(Filters.eq("_id", "mongo:checkpoint:content:" + generation)).first().getString("checkpoint_content"));

		var storage = saver.checkpointStorage(blobStore);
		var page = storage.readHistoryPage(thread, null, 1);
		var earlier = storage.readHistoryPage(thread, page.nextBeforeSequence(), 10);
		assertTrue(earlier.checkpoints().stream().anyMatch(checkpoint -> first.equals(checkpoint.getId())));
		assertTrue(earlier.checkpoints().stream().anyMatch(checkpoint -> second.equals(checkpoint.getId())));
	}

	@Test
	void remembersTheLastReleasedLegacyGenerationWhenItsThreadNameIsReused() throws Exception {
		var run = thread("legacy-archive");
		var legacy = MongoSaver.builder().client(client).databaseName(databaseName).managedCheckpoints(false).build();
		var selected = legacy.put(run, checkpoint("legacy"));
		legacy.release(run);
		legacy.activateManagedCheckpointWrites();
		var managed = saver(client);
		var storage = managed.checkpointStorage(null);
		assertEquals("legacy", storage.readForkSource(selected).orElseThrow().getState().get("marker"));

		managed.put(run, checkpoint("new generation"));
		assertEquals("new generation", storage.readLatest(run).orElseThrow().getState().get("marker"));
		assertEquals("legacy", storage.readForkSource(selected).orElseThrow().getState().get("marker"));
		assertEquals(0, managed.pruneArchivedThreads(Duration.ofMillis(1), 10));
	}

	private String insertBareHistory(String first, String second, String generation) throws Exception {
		String serialized;
		try (var bytes = new ByteArrayOutputStream(); var object = new ObjectOutputStream(bytes)) {
			object.writeInt(2);
			writeBare(object, second, "before");
			writeBare(object, first, "very old");
			object.flush();
			serialized = Base64.getEncoder().encodeToString(bytes.toByteArray());
		}
		db.getCollection("thread_meta").insertOne(new Document("_id", "mongo:thread:meta:legacy")
			.append("thread_id", generation).append("is_released", false));
		db.getCollection("checkpoint_collection").insertOne(new Document("_id", "mongo:checkpoint:content:" + generation)
			.append("checkpoint_content", serialized));
		return serialized;
	}

	private static void writeBare(ObjectOutputStream out, String id, String value) throws Exception {
		out.writeUTF(id);
		out.writeBoolean(true);
		out.writeUTF("prepare");
		out.writeBoolean(true);
		out.writeUTF("finish");
		StateGraph.DEFAULT_JACKSON_SERIALIZER.writeData(Map.of(LARGE, value, "read", true,
				"__spring_ai_alibaba_checkpoint_format__", "checkpoint-v1"), out);
	}

	@Test
	void coldResumeOfTenMebibytesDoesNotQueryChunksUntilTheKeyIsAccessed() throws Exception {
		var payload = new byte[10 * 1024 * 1024];
		payload[0] = 27;
		payload[payload.length - 1] = 36;
		var run = thread("large");
		graph().compile(config(saver(client), store(client, new SimpleMeterRegistry()), "finish"))
			.stream(Map.of(LARGE, payload), run).blockLast(TIMEOUT);
		assertEquals(3, count(MongoCheckpointDatabase.CHUNKS));

		var commands = new AtomicInteger();
		try (var coldClient = monitored(new CommandListener() {
			@Override
			public void commandStarted(CommandStartedEvent event) {
				if ("find".equals(event.getCommandName()) && event.getCommand().getString("find").getValue()
					.equals(MongoCheckpointDatabase.CHUNKS)) {
					commands.incrementAndGet();
				}
			}
		})) {
			var meters = new SimpleMeterRegistry();
			var graph = graph().compile(config(saver(coldClient), store(coldClient, meters), "finish"));
			var output = graph.stream(Map.of(), run.withResume()).blockLast(TIMEOUT).state();
			assertTrue(output.<Boolean>value("done").orElseThrow());
			assertTrue(output.data().keySet().contains(LARGE));
			assertFalse(graph.getStateHistory(run).isEmpty());
			assertEquals(0, commands.get());
			assertEquals(0, meters.summary("spring.ai.alibaba.checkpoint.resume.blob.reads").totalAmount());
			assertEquals(0, meters.summary("spring.ai.alibaba.checkpoint.resume.blob.bytes").totalAmount());

			assertArrayEquals(payload, graph.getState(run).state().value(LARGE, byte[].class).orElseThrow());
			assertEquals(1, commands.get());
			assertEquals(payload.length, meters.counter("spring.ai.alibaba.checkpoint.blob.read.bytes").count());
		}
	}

	@Test
	void competingRestoresAndExpiredExecutionsCannotOverwriteTheWinner() throws Exception {
		var writer = saver(client);
		var run = thread("concurrent");
		graph().compile(config(writer, store(client, new SimpleMeterRegistry()), "finish"))
			.stream(Map.of(LARGE, "keep"), run).blockLast(TIMEOUT);
		var before = writer.get(run).orElseThrow().externalValues().get(LARGE);
		try (var other = MongoClients.create(uri)) {
			var successor = saver(other);
			var entered = new CountDownLatch(1);
			var finish = new CountDownLatch(1);
			var executed = new AtomicInteger();
			var definition = new StateGraph().addNode("prepare", (state, config) -> completedFuture(Map.of()))
				.addNode("finish", (state, config) -> CompletableFuture.supplyAsync(() -> {
					executed.incrementAndGet();
					entered.countDown();
					await(finish);
					return Map.of("done", true);
				}))
				.addEdge(START, "prepare").addEdge("prepare", "finish").addEdge("finish", END);
			var retainedOnly = CompileConfig.builder()
				.saverConfig(SaverConfig.builder().register(writer).build())
				.checkpointBlobStore(store(client, new SimpleMeterRegistry())).interruptBefore("finish").build();
			var active = definition.compile(retainedOnly).stream(Map.of(), run.withResume()).last().toFuture();
			try {
				assertTrue(entered.await(10, TimeUnit.SECONDS));
				var contender = definition.compile(config(successor, store(other, new SimpleMeterRegistry()), "finish"));
				assertThrows(IllegalStateException.class, () -> contender.stream(Map.of(), run.withResume()).blockLast(TIMEOUT));
			}
			finally {
				finish.countDown();
			}
			assertTrue(active.get(10, TimeUnit.SECONDS).state().<Boolean>value("done").orElseThrow());
			assertEquals(1, executed.get());
			assertEquals(before, writer.get(run).orElseThrow().externalValues().get(LARGE));

			try (var original = writer.acquireExecutionLease(run)) {
				db.getCollection("execution_lease").updateOne(Filters.eq("_id", "concurrent"),
						Updates.set("expiresAt", new Date(0)));
				try (var replacement = successor.acquireExecutionLease(run)) {
					successor.put(replacement.configure(run), checkpoint("new owner"));
					assertThrows(IllegalStateException.class, () -> writer.put(original.configure(run), checkpoint("stale")));
				}
			}
			assertEquals("new owner", writer.get(run).orElseThrow().getState().get("marker"));
		}
	}

	@Test
	void forkValidationFailureRollsBackChildRecordsAndExternalBodies() throws Exception {
		var saver = saver(client);
		var setup = config(saver, store(client, new SimpleMeterRegistry()));
		var child = graph().compile(CompileConfig.builder(setup).interruptBefore("finish").build());
		var parent = new StateGraph().addNode("sub", child).addEdge(START, "sub").addEdge("sub", END).compile(setup);
		var run = thread("atomic");
		assertInstanceOf(InterruptionMetadata.class, parent.stream(Map.of(LARGE, "original"), run).blockLast(TIMEOUT));
		var source = parent.getState(run).config();
		var before = counts();
		db.runCommand(new Document("collMod", MongoCheckpointDatabase.RECORDS)
			.append("validator", new Document("thread", new Document("$ne", "atomic"))));
		try {
			assertThrows(MongoWriteException.class, () -> parent.forkState(source, Map.of(LARGE, "failed"), null));
			assertEquals(before, counts());
		}
		finally {
			db.runCommand(new Document("collMod", MongoCheckpointDatabase.RECORDS).append("validator", new Document()));
		}
		var fork = parent.forkState(source, Map.of(LARGE, "replacement"), null);
		assertEquals("replacement", parent.getState(fork).state().value(LARGE).orElseThrow());
		assertEquals("original", parent.getState(source).state().value(LARGE).orElseThrow());
	}

	@Test
	void historicalForkUsesTheExactChildEvenWhenItIsArchived() throws Exception {
		var saver = saver(client);
		var blobs = store(client, new SimpleMeterRegistry());
		var setup = config(saver, blobs);
		var child = graph().compile(CompileConfig.builder(setup).interruptBefore("finish").build());
		var parent = new StateGraph().addNode("sub", child).addEdge(START, "sub").addEdge("sub", END).compile(setup);
		var run = thread("historical");
		assertInstanceOf(InterruptionMetadata.class,
				parent.stream(Map.of(LARGE, "first", "read", true), run).blockLast(TIMEOUT));
		var early = parent.getState(run).config();
		var childRef = ChildCheckpoint.decode(saver.get(early).orElseThrow().runtimeData().get(ChildCheckpoint.KEY))
			.orElseThrow();
		assertEquals("first", parent.stream(Map.of(), run.withResume()).blockLast(TIMEOUT).state()
			.value("observed").orElseThrow());
		assertInstanceOf(InterruptionMetadata.class,
				parent.stream(Map.of(LARGE, "second", "read", true), run).blockLast(TIMEOUT));
		var late = ChildCheckpoint.decode(saver.get(run).orElseThrow().runtimeData().get(ChildCheckpoint.KEY)).orElseThrow();
		assertNotEquals(childRef.checkpointId(), late.checkpointId());
		var tag = saver.release(childRef.select(run));
		assertTrue(tag.checkpoints().stream().anyMatch(cp -> cp.getId().equals(childRef.checkpointId())));
		ageArchives();
		assertEquals(0, saver.pruneArchivedThreads(Duration.ofDays(1), 10));
		blobs.setDeletionEnabled(true);
		assertEquals(0, sweepTwice(blobs));
		var fork = parent.forkState(early, Map.of(), null);
		assertEquals("first", parent.stream(Map.of(), fork.withResume()).blockLast(TIMEOUT).state()
			.value("observed").orElseThrow());
	}

	@Test
	void observeModeAndActivePinsProtectArchivedBodyChunks() throws Exception {
		var saver = saver(client);
		var blobs = store(client, new SimpleMeterRegistry());
		var graph = graph().compile(config(saver, blobs, "finish"));
		var run = thread("archive");
		graph.stream(Map.of(LARGE, "protected"), run).blockLast(TIMEOUT);
		var snapshot = graph.getState(run).state();
		var tag = saver.release(run);
		assertFalse(tag.checkpoints().isEmpty());
		blobs.putIfAbsent("orphan", new byte[] {1, 2, 3});
		var observation = blobs.collectGarbage(Duration.ZERO, 100);
		assertFalse(observation.deletionEnabled());
		assertEquals(1, observation.candidates());
		assertEquals(3, observation.candidateBytes());
		assertEquals(2, count(MongoCheckpointDatabase.CHUNKS));
		blobs.setDeletionEnabled(true);
		assertEquals(0, blobs.collectGarbage(Duration.ofDays(1), 100).deleted());
		assertEquals(1, blobs.collectGarbage(Duration.ZERO, 100).deleted());
		ageArchives();
		assertEquals(1, saver.pruneArchivedThreads(Duration.ofDays(1), 10));
		assertEquals(0, sweepTwice(blobs));
		assertEquals("protected", snapshot.value(LARGE).orElseThrow());
		db.getCollection("checkpoint_blob_leases").updateMany(new Document(), Updates.set("expiresAt", new Date(0)));
		assertEquals(1, sweepTwice(blobs));
		assertEquals(0, count(MongoCheckpointDatabase.CHUNKS));
	}

	@Test
	void collectorCannotDeleteAnOrphanWhileAnIndependentWriterPublishesItsReference() throws Exception {
		var ready = new CountDownLatch(1);
		var finish = new CountDownLatch(1);
		var body = new byte[] {4, 2};
		var store = store(client, new SimpleMeterRegistry());
		saver(client);
		store.putIfAbsent("race", body);
		store.setDeletionEnabled(true);
		assertEquals(0, store.collectGarbage(Duration.ZERO, 100).deleted());

		try (var sender = monitored(new CommandListener() {
			@Override
			public void commandStarted(CommandStartedEvent event) {
				if ("insert".equals(event.getCommandName()) && event.getCommand().getString("insert").getValue()
						.equals(MongoCheckpointDatabase.RECORDS)) {
					ready.countDown();
					await(finish);
				}
			}
		})) {
			var capability = saver(sender).checkpointStorage(store(sender, new SimpleMeterRegistry()));
			var version = Map.of("namespace", NAMESPACE, "version", "race", "codec", "bytes-v1");
			var cp = checkpoint("race").withStoredState(Map.of(), Map.of(), Map.of(LARGE, version), true);
			var publisher = CompletableFuture.runAsync(() -> {
				try {
					capability.commit(new CheckpointStorage.Write(thread("race"), cp, Map.of(), 0), null);
				}
				catch (Exception ex) {
					throw new IllegalStateException(ex);
				}
			});
			CompletableFuture<MongoCheckpointBlobStore.GcResult> collector;
			try {
				assertTrue(ready.await(10, TimeUnit.SECONDS));
				collector = CompletableFuture.supplyAsync(() -> store.collectGarbage(Duration.ZERO, 100));
				var waiting = collector;
				assertThrows(TimeoutException.class, () -> waiting.get(200, TimeUnit.MILLISECONDS));
			}
			finally {
				finish.countDown();
			}
			publisher.get(15, TimeUnit.SECONDS);
			assertEquals(0, collector.get(15, TimeUnit.SECONDS).deleted());
			assertArrayEquals(body, store.get("race"));
		}
	}

	@Test
	void staleRevisionCannotReplaceAnUpdatedCheckpointOrPublishAnOrphan() throws Exception {
		var a = saver(client).checkpointStorage(store(client, new SimpleMeterRegistry()));
		var b = saver(client).checkpointStorage(store(client, new SimpleMeterRegistry()));
		var selected = a.commit(new CheckpointStorage.Write(thread("revision"), checkpoint("initial"), Map.of(), 0), null);
		var stale = b.readCheckpoint(selected, null).orElseThrow();
		var update = a.readCheckpoint(selected, null).orElseThrow()
			.withStoredState(Map.of("marker", "updated"), Map.of(), Map.of(), false);
		a.commit(new CheckpointStorage.Write(selected, update, Map.of(), 0), null);
		var missing = Map.of("namespace", NAMESPACE, "version", "unused", "codec", "bytes-v1");
		var bad = stale.withStoredState(Map.of(), Map.of(), Map.of(LARGE, missing), true);
		assertThrows(IllegalStateException.class,
				() -> b.commit(new CheckpointStorage.Write(selected, bad, Map.of("unused", new byte[] {5}), 1), null));
		assertEquals("updated", b.readCheckpoint(selected, null).orElseThrow().getState().get("marker"));
		assertEquals(0, count(MongoCheckpointDatabase.CHUNKS));
	}

	@Test
	void defaultParallelModeCanForkAColdPauseWithoutReplayingFinishedTasks() throws Exception {
		var prepares = new AtomicInteger();
		var siblings = new AtomicInteger();
		var definition = new StateGraph(() -> Map.of("results", new AppendStrategy()))
			.addNode("prepare", (state, run) -> {
				prepares.incrementAndGet();
				return completedFuture(Map.of("prepared", true));
			})
			.addNode("pause", (state, run) -> state.value("paused").isEmpty()
				? completedFuture(new NodePause(InterruptionMetadata.builder("pause", state)
					.interruptionId("approval").build()).withUpdates(Map.of("paused", true)))
				: completedFuture(Map.of("results", "resumed")))
			.addNode("sibling", (state, run) -> {
				siblings.incrementAndGet();
				return completedFuture(Map.of("results", "sibling"));
			})
			.addNode("join", (state, run) -> completedFuture(Map.of()))
			.addEdge(START, "prepare").addEdge(START, "sibling").addEdge("prepare", "pause")
			.addEdge("pause", "join").addEdge("sibling", "join").addEdge("join", END);
		var run = thread("parallel");
		var initial = definition.compile(deltaConfig());
		var paused = assertInstanceOf(InterruptionMetadata.class,
				initial.stream(Map.of("results", List.of("base")), run).blockLast(TIMEOUT));
		var historical = initial.getState(run).config();
		var cold = definition.compile(deltaConfig());
		var branch = cold.forkState(historical, Map.of(), null);
		var output = cold.stream(Map.of(), RunnableConfig.builder(branch).addHumanFeedback(paused).build())
			.blockLast(TIMEOUT).state();
		assertEquals(List.of("base", "resumed", "sibling"), output.value("results").orElseThrow());
		assertEquals(List.of("base"), cold.getState(historical).state().value("results").orElseThrow());
		assertEquals(1, prepares.get());
		assertEquals(1, siblings.get());
	}

	@Test
	void retainedDeltasCanReplayMessageUpdatesAndDeletesWithWritesDisabled() throws Exception {
		var definition = new StateGraph(() -> Map.of("results", new MessageIdStrategy()))
			.addNode("replace", (state, run) -> completedFuture(Map.of("results", message("a", "changed"))))
			.addNode("remove", (state, run) -> completedFuture(Map.of("results", new RemoveMessage("b"))))
			.addEdge(START, "replace").addEdge("replace", "remove").addEdge("remove", END);
		var run = thread("delta");
		definition.compile(deltaConfig()).stream(Map.of("results", List.of(message("a", "first"), message("b", "gone"))), run)
			.blockLast(TIMEOUT);
		assertTrue(saver(client).get(run).orElseThrow().externalValues().get("results").containsKey("deltaParts"));
		var cold = definition.compile(config(saver(client), store(client, new SimpleMeterRegistry())));
		List<Message> restored = cold.getState(run).state().<List<Message>>value("results").orElseThrow();
		assertEquals(List.of("changed"), restored.stream().map(Message::getText).toList());
	}

	private CompileConfig deltaConfig() {
		return CompileConfig.builder(config(saver(client), store(client, new SimpleMeterRegistry())))
			.externalizeCheckpointKeys(LARGE, "results").checkpointDeltaKeys("results").taskCheckpoints(false).build();
	}

	private MongoSaver saver(MongoClient connection) {
		return MongoSaver.builder().client(connection).databaseName(databaseName).managedCheckpoints(true).build();
	}

	private MongoCheckpointBlobStore store(MongoClient connection, SimpleMeterRegistry meters) {
		return new MongoCheckpointBlobStore(connection, databaseName, NAMESPACE, meters, Duration.ofMinutes(5));
	}

	static CompileConfig config(MongoSaver saver, MongoCheckpointBlobStore blobs, String... interrupts) {
		return CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build())
			.checkpointBlobStore(blobs).externalizeCheckpointKeys(LARGE).interruptBefore(interrupts).build();
	}

	static RunnableConfig thread(String name) {
		return RunnableConfig.builder().threadId(name).build();
	}

	static StateGraph graph() throws Exception {
		return new StateGraph(() -> Map.of(LARGE, new ReplaceStrategy(), "read", new ReplaceStrategy()))
			.addNode("prepare", (state, run) -> completedFuture(Map.of()))
			.addNode("finish", (state, run) -> completedFuture(state.<Boolean>value("read").orElse(false)
				? Map.of("observed", state.value(LARGE).orElseThrow()) : Map.of("done", true)))
			.addEdge(START, "prepare").addEdge("prepare", "finish").addEdge("finish", END);
	}

	private static Checkpoint checkpoint(String value) {
		return Checkpoint.builder().nodeId("prepare").nextNodeId("finish").state(Map.of("marker", value)).build();
	}

	private static UserMessage message(String id, String text) {
		return UserMessage.builder().text(text).metadata(Map.of(MessageIdStrategy.MESSAGE_ID, id)).build();
	}

	private static MongoClient monitored(CommandListener listener) {
		return MongoClients.create(MongoClientSettings.builder().applyConnectionString(new ConnectionString(uri))
			.addCommandListener(listener).build());
	}

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(15, TimeUnit.SECONDS)) {
				throw new IllegalStateException("Timed out waiting for the concurrent MongoDB operation");
			}
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
	}

	private void ageArchives() {
		db.getCollection("managed_checkpoint_archives").updateMany(new Document(),
				Updates.set("archivedAt", new Date(System.currentTimeMillis() - Duration.ofDays(2).toMillis())));
	}

	private List<Long> counts() {
		return List.of(count("managed_checkpoint_threads"), count(MongoCheckpointDatabase.RECORDS),
				count("checkpoint_blob_versions"), count(MongoCheckpointDatabase.CHUNKS));
	}

	private long count(String collection) {
		return db.getCollection(collection).countDocuments();
	}

	private static long sweepTwice(MongoCheckpointBlobStore blobs) {
		return blobs.collectGarbage(Duration.ZERO, 100).deleted() + blobs.collectGarbage(Duration.ZERO, 100).deleted();
	}

}
