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
package com.alibaba.cloud.ai.graph.checkpoint.savers.redis;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.PublishedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.ChildCheckpoint;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.serializer.StateSerializer;
import com.alibaba.cloud.ai.graph.state.RemoveMessage;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.ObjectInput;
import java.io.ObjectOutput;
import java.io.ObjectOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.Socket;
import java.net.URI;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.redisson.Redisson;
import org.redisson.api.NameMapper;
import org.redisson.api.RMap;
import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.ByteArrayCodec;
import org.redisson.config.Config;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.EnabledIfDockerAvailable;
import org.testcontainers.utility.DockerImageName;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.KeyValueExecutionLease;

import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.PREFIX;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.KeyValueCheckpointStorage.checkpointKey;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfDockerAvailable
@EnabledIf("isCI")
class RedisCheckpointStorageTest {

	private static final Duration TIMEOUT = Duration.ofSeconds(30);
	private static final String LARGE = "large";
	private static final String NAMESPACE = "contract";

	private static GenericContainer<?> redis;
	private static String address;

	private RedissonClient client;
	private String keyPrefix;

	static boolean isCI() {
		return "true".equalsIgnoreCase(System.getProperty("CI", System.getenv("CI")));
	}

	@BeforeAll
	static void setup() {
		address = System.getenv("SAA_REDIS_CHECKPOINT_TEST_ADDRESS");
		if (address == null) {
			redis = persistentRedis();
			redis.start();
			address = "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379);
		}
	}

	static GenericContainer<?> persistentRedis() {
		return new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(6379)
			.withCommand("redis-server", "--appendonly", "yes", "--appendfsync", "always", "--maxmemory-policy", "noeviction");
	}

	@AfterAll
	static void shutdown() {
		if (redis != null) {
			redis.close();
		}
	}

	@BeforeEach
	void scopedClient() {
		keyPrefix = "saa-contract-" + UUID.randomUUID() + ":";
		client = newClient();
	}

	@AfterEach
	void closeClient() {
		client.shutdown();
	}

	private RedissonClient newClient() {
		var config = configClient(address);
		config.useSingleServer().setNameMapper(new NameMapper() {
			@Override
			public String map(String name) {
				return keyPrefix + name;
			}

			@Override
			public String unmap(String name) {
				return name.startsWith(keyPrefix) ? name.substring(keyPrefix.length()) : name;
			}
		});
		return Redisson.create(config);
	}

	static Config configClient(String uri) {
		var config = new Config();
		config.useSingleServer().setAddress(uri).setConnectionMinimumIdleSize(1).setConnectionPoolSize(4);
		return config;
	}

	@Test
	void freshNamespaceDefaultsToManaged() {
		assertTrue(RedisSaver.builder().redisson(client).build().managedCheckpointsEnabled());
		assertTrue(RedisSaver.builder().redisson(client).build().managedCheckpointsEnabled());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void plainPutAllowsStaleAppendAcrossRedisClients(boolean managed) throws Exception {
		var other = newClient();
		try {
			var first = saver(client, managed);
			var second = saver(other, managed);
			var run = thread("plain");
			first.put(run, checkpoint("initial"));
			assertEquals(first.get(run).orElseThrow().getId(), second.get(run).orElseThrow().getId());
			first.put(run, checkpoint("first-turn"));
			second.put(run, checkpoint("second-turn"));
			assertEquals(List.of("second-turn", "first-turn", "initial"),
					first.list(run).stream().map(cp -> cp.getState().get("marker")).toList());
		}
		finally {
			other.shutdown();
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestRejectsStaleAppendWithoutChangingHistory(boolean managed) throws Exception {
		var other = newClient();
		try {
			var first = saver(client, managed);
			var second = saver(other, managed);
			var run = thread("conditional");
			first.put(run, checkpoint("initial"));
			var base = first.get(run).orElseThrow().getId();
			assertEquals(base, second.get(run).orElseThrow().getId());

			var winner = checkpoint("winner");
			var result = first.putIfLatest(run, base, winner);
			assertEquals(winner.getId(), result.checkPointId().orElseThrow());
			assertThrows(IllegalStateException.class, () -> second.putIfLatest(run, base, checkpoint("stale")));
			assertEquals(winner.getId(), second.get(run).orElseThrow().getId());
			assertEquals(List.of(winner.getId(), base), first.list(run).stream().map(Checkpoint::getId).toList());
		}
		finally {
			other.shutdown();
		}
	}

	@ParameterizedTest
	@CsvSource({ "true, true", "true, false", "false, true", "false, false" })
	void putIfLatestAllowsOnlyOneConcurrentWriter(boolean managed, boolean empty) throws Exception {
		var other = newClient();
		var executor = Executors.newFixedThreadPool(2);
		try {
			var first = saver(client, managed);
			var second = saver(other, managed);
			var run = thread("race");
			var initial = checkpoint("initial");
			if (!empty) {
				first.put(run, initial);
			}
			var base = empty ? null : initial.getId();
			var ready = new CountDownLatch(2);
			var a = executor.submit(() -> tryAppend(first, run, base, checkpoint("a"), ready));
			var b = executor.submit(() -> tryAppend(second, run, base, checkpoint("b"), ready));
			var firstId = a.get(20, TimeUnit.SECONDS);
			var secondId = b.get(20, TimeUnit.SECONDS);
			assertTrue((firstId == null) != (secondId == null), "Exactly one append should succeed");
			var winner = firstId != null ? firstId : secondId;
			assertEquals(empty ? List.of(winner) : List.of(winner, base),
					second.list(run).stream().map(Checkpoint::getId).toList());
		}
		finally {
			executor.shutdownNow();
			other.shutdown();
		}
	}

	private static String tryAppend(RedisSaver saver, RunnableConfig run, String base, Checkpoint next,
			CountDownLatch ready) throws Exception {
		assertEquals(base, saver.get(run).map(Checkpoint::getId).orElse(null));
		ready.countDown();
		await(ready);
		try {
			return saver.putIfLatest(run, base, next).checkPointId().orElseThrow();
		}
		catch (IllegalStateException conflict) {
			// A lock timeout or an exhausted transaction retry is not a stale append.
			assertTrue(conflict.getMessage().startsWith("checkpoint append rejected:"), conflict::getMessage);
			return null;
		}
	}

	@Test
	void putIfLatestRechecksTheOriginalBaseOnManagedTransactionRetry() throws Exception {
		var run = thread("retry");
		var writer = saver(client);
		var initial = checkpoint("initial");
		var stale = checkpoint("stale");
		var winner = checkpoint("winner");
		writer.put(run, initial);
		var ready = new CountDownLatch(1);
		var proceed = new CountDownLatch(1);
		var other = newClient();
		var executor = Executors.newSingleThreadExecutor();
		try {
			// Interleave another append after validation but before the Redis transaction commits.
			var paused = saver(blockCommit(other, checkpointKey(stale.getId()), ready, proceed));
			var result = executor.submit(() -> paused.putIfLatest(run, initial.getId(), stale));
			try {
				await(ready);
				writer.putIfLatest(run, initial.getId(), winner);
			}
			finally {
				proceed.countDown();
			}
			var failure = assertThrows(ExecutionException.class, () -> result.get(15, TimeUnit.SECONDS));
			var conflict = assertInstanceOf(IllegalStateException.class, failure.getCause());
			assertTrue(conflict.getMessage().contains(winner.getId()), conflict::getMessage);
			assertEquals(List.of(winner.getId(), initial.getId()), writer.list(run).stream().map(Checkpoint::getId).toList());
		}
		finally {
			executor.shutdownNow();
			other.shutdown();
		}
	}

	@Test
	void putIfLatestCannotOverwriteAWriterAfterLosingTheLegacyLock() throws Exception {
		var run = thread("lock-loss");
		var initial = checkpoint("initial");
		var winner = checkpoint("winner");
		var other = newClient();
		try {
			var successor = RedisSaver.builder().redisson(other).managedCheckpoints(false).build();
			successor.put(run, initial);
			var paused = legacySaverDuringWrite(() -> {
				assertTrue(other.getLock("graph:checkpoint:lock:lock-loss").forceUnlock());
				assertDoesNotThrow(() -> successor.putIfLatest(run, initial.getId(), winner));
			});
			assertThrows(IllegalStateException.class, () -> paused.putIfLatest(run, initial.getId(), checkpoint("stale")));
			assertEquals(winner.getId(), successor.get(run).orElseThrow().getId());
		}
		finally {
			other.shutdown();
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void legacyAppendCannotCommitAfterReleaseBetweenPreflightAndEval(boolean reopen) throws Exception {
		var run = thread("release-race");
		var initial = checkpoint("initial");
		var writer = saver(client, false);
		writer.put(run, initial);
		var id = client.getMap("graph:thread:meta:release-race").get("thread_id");
		var key = "graph:checkpoint:content:" + id;
		var history = client.<byte[]>getBucket(key, ByteArrayCodec.INSTANCE);
		var before = history.get();
		var ready = new CountDownLatch(1);
		var proceed = new CountDownLatch(1);
		var other = newClient();
		var executor = Executors.newSingleThreadExecutor();
		try {
			var paused = saver(blockCommit(other, keyPrefix + key, ready, proceed), false);
			var stale = executor.submit(() -> paused.putIfLatest(run, initial.getId(), checkpoint("stale")));
			var next = checkpoint("new generation");
			try {
				await(ready);
				assertTrue(client.getLock("graph:checkpoint:lock:release-race").forceUnlock());
				var tag = writer.release(run);
				assertEquals(List.of(initial.getId()), tag.checkpoints().stream().map(Checkpoint::getId).toList());
				if (reopen) {
					writer.put(run, next);
				}
			}
			finally {
				proceed.countDown();
			}
			var failure = assertThrows(ExecutionException.class, () -> stale.get(15, TimeUnit.SECONDS));
			var conflict = assertInstanceOf(IllegalStateException.class, failure.getCause());
			assertTrue(conflict.getMessage().startsWith("checkpoint append rejected:"), conflict::getMessage);
			assertArrayEquals(before, history.get());
			assertEquals(reopen ? List.of(next.getId()) : List.of(), writer.list(run).stream().map(Checkpoint::getId).toList());
		}
		finally {
			executor.shutdownNow();
			other.shutdown();
		}
	}

	@Test
	void legacyFirstAppendCannotReplaceAGenerationOpenedBeforeEval() throws Exception {
		var run = thread("first-race");
		var writer = saver(client, false);
		var winner = checkpoint("winner");
		var ready = new CountDownLatch(1);
		var proceed = new CountDownLatch(1);
		var other = newClient();
		var executor = Executors.newSingleThreadExecutor();
		try {
			var meta = "graph:thread:meta:first-race";
			var paused = saver(blockCommit(other, keyPrefix + meta, ready, proceed), false);
			var stale = executor.submit(() -> paused.putIfLatest(run, null, checkpoint("stale")));
			try {
				await(ready);
				assertFalse(client.getMap(meta).isExists());
				assertTrue(client.getLock("graph:checkpoint:lock:first-race").forceUnlock());
				writer.putIfLatest(run, null, winner);
			}
			finally {
				proceed.countDown();
			}
			var failure = assertThrows(ExecutionException.class, () -> stale.get(15, TimeUnit.SECONDS));
			assertInstanceOf(IllegalStateException.class, failure.getCause());
			assertEquals(List.of(winner.getId()), writer.list(run).stream().map(Checkpoint::getId).toList());
		}
		finally {
			executor.shutdownNow();
			other.shutdown();
		}
	}

	@Test
	void legacyFirstAppendCannotStealAnInProgressPlainReopen() throws Exception {
		var run = thread("reopen-race");
		var metaKey = "graph:thread:meta:reopen-race";
		var meta = client.<String, String>getMap(metaKey);
		var writer = saver(client, false);
		writer.put(run, checkpoint("initial"));
		writer.release(run);
		var previous = meta.get("thread_id");
		var ready = new CountDownLatch(1);
		var proceed = new CountDownLatch(1);
		var mapped = new CountDownLatch(1);
		var finish = new CountDownLatch(1);
		var other = newClient();
		var executor = Executors.newFixedThreadPool(2);
		try {
			var paused = saver(blockCommit(other, keyPrefix + metaKey, ready, proceed), false);
			var stale = executor.submit(() -> paused.putIfLatest(run, null, checkpoint("stale")));
			await(ready);
			assertTrue(client.getLock("graph:checkpoint:lock:reopen-race").forceUnlock());

			var reopening = saver(blockAfterThreadId(client, metaKey, mapped, finish), false);
			var winner = checkpoint("winner");
			var plain = executor.submit(() -> reopening.put(run, winner));
			await(mapped);
			var generation = meta.get("thread_id");
			assertNotEquals(previous, generation);
			assertEquals("true", meta.get("is_released"));
			proceed.countDown();
			var failure = assertThrows(ExecutionException.class, () -> stale.get(15, TimeUnit.SECONDS));
			var conflict = assertInstanceOf(IllegalStateException.class, failure.getCause());
			assertTrue(conflict.getMessage().startsWith("checkpoint append rejected:"), conflict::getMessage);

			finish.countDown();
			assertEquals(winner.getId(), plain.get(15, TimeUnit.SECONDS).checkPointId().orElseThrow());
			assertEquals(generation, meta.get("thread_id"));
			assertEquals(List.of(winner.getId()), writer.list(run).stream().map(Checkpoint::getId).toList());
		}
		finally {
			proceed.countDown();
			finish.countDown();
			executor.shutdownNow();
			other.shutdown();
		}
	}

	@Test
	void putIfLatestCannotRestoreHistoryThatExpiresDuringLegacySerialization() throws Exception {
		var run = thread("expire-during-write");
		var initial = checkpoint("initial");
		var writer = RedisSaver.builder().redisson(client).managedCheckpoints(false).build();
		writer.put(run, initial);
		var id = client.getMap("graph:thread:meta:expire-during-write").get("thread_id");
		var content = client.getBucket("graph:checkpoint:content:" + id);
		var paused = legacySaverDuringWrite(() -> assertTrue(content.expire(Duration.ZERO)));
		assertThrows(IllegalStateException.class, () -> paused.putIfLatest(run, initial.getId(), checkpoint("stale")));
		assertFalse(content.isExists());
	}

	// Run once after the latest id check, before the serialized history reaches Redis.
	private RedisSaver legacySaverDuringWrite(Runnable action) {
		var serializer = new StateSerializer(OverAllState::new) {
			private boolean fired;

			@Override
			public void writeData(Map<String, Object> data, ObjectOutput out) throws IOException {
				if (!fired) {
					fired = true;
					action.run();
				}
				StateGraph.DEFAULT_JACKSON_SERIALIZER.writeData(data, out);
			}

			@Override
			public Map<String, Object> readData(ObjectInput in) throws IOException, ClassNotFoundException {
				return StateGraph.DEFAULT_JACKSON_SERIALIZER.readData(in);
			}
		};
		return RedisSaver.builder().redisson(client).managedCheckpoints(false).stateSerializer(serializer).build();
	}

	@Test
	void putIfLatestPreservesLegacyTtlAndRejectsExpiredContent() throws Exception {
		var saver = RedisSaver.builder().redisson(client).managedCheckpoints(false).ttl(1, TimeUnit.MINUTES).build();
		var run = thread("ttl");
		var initial = checkpoint("initial");
		var next = checkpoint("next");
		saver.putIfLatest(run, null, initial);
		saver.putIfLatest(run, initial.getId(), next);
		var meta = client.getMap("graph:thread:meta:ttl");
		var threadId = meta.get("thread_id");
		var reverse = client.getMap("graph:thread:reverse:" + threadId);
		assertEquals("ttl", reverse.get("thread_name"));
		assertTrue(meta.remainTimeToLive() > 0);
		assertTrue(reverse.remainTimeToLive() > 0);
		var content = client.getBucket("graph:checkpoint:content:" + threadId);
		long remaining = content.remainTimeToLive();
		assertTrue(remaining > 0 && remaining <= TimeUnit.MINUTES.toMillis(1));
		// Expire only the history while the thread mapping is still present.
		assertTrue(content.expire(Duration.ZERO));
		assertThrows(IllegalStateException.class, () -> saver.putIfLatest(run, next.getId(), checkpoint("stale")));
		assertFalse(content.isExists());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestCannotRecreateMissingOrReleasedThreads(boolean managed) throws Exception {
		var saver = saver(client, managed);
		var run = thread("released");
		assertThrows(IllegalStateException.class, () -> saver.putIfLatest(run, "missing", checkpoint("stale")));
		assertTrue(saver.get(run).isEmpty());
		if (!managed) {
			assertFalse(client.getMap("graph:thread:meta:released").isExists());
		}
		var initial = checkpoint("initial");
		saver.put(run, initial);
		saver.release(run);
		assertThrows(IllegalStateException.class, () -> saver.putIfLatest(run, initial.getId(), checkpoint("stale")));
		assertTrue(saver.get(run).isEmpty());
		if (!managed) {
			assertEquals("true", client.getMap("graph:thread:meta:released").get("is_released"));
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestCannotReuseAnOlderCheckpointId(boolean managed) throws Exception {
		var saver = saver(client, managed);
		var run = thread("id-reuse");
		var initial = checkpoint("initial");
		var next = checkpoint("next");
		saver.put(run, initial);
		saver.putIfLatest(run, initial.getId(), next);
		assertThrows(IllegalStateException.class, () -> saver.putIfLatest(run, next.getId(), initial));
		assertEquals(List.of(next.getId(), initial.getId()), saver.list(run).stream().map(Checkpoint::getId).toList());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestAcceptsNullOnlyForAnEmptyHistoryAndIgnoresSelectors(boolean managed) throws Exception {
		var saver = saver(client, managed);
		var run = thread("append-only");
		var initial = checkpoint("initial");
		var selected = saver.putIfLatest(run, null, initial);
		assertThrows(IllegalStateException.class, () -> saver.putIfLatest(run, null, checkpoint("already initialized")));
		var next = checkpoint("next");
		saver.putIfLatest(selected, initial.getId(), next);
		assertThrows(IllegalStateException.class,
				() -> saver.putIfLatest(selected, initial.getId(), checkpoint("stale")));
		assertEquals(List.of(next.getId(), initial.getId()), saver.list(run).stream().map(Checkpoint::getId).toList());
		saver.release(run);
		var reopened = checkpoint("reopened");
		saver.putIfLatest(run, null, reopened);
		assertEquals(List.of(reopened.getId()), saver.list(run).stream().map(Checkpoint::getId).toList());
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestStillFencesAnExpiredLeaseWithAMatchingBase(boolean managed) throws Exception {
		var saver = saver(client, managed);
		var run = thread("leased");
		var initial = checkpoint("initial");
		var next = checkpoint("next");
		saver.put(run, initial);
		RunnableConfig expired;
		try (var lease = saver.acquireExecutionLease(run)) {
			assertThrows(IllegalStateException.class,
					() -> saver.putIfLatest(run, initial.getId(), checkpoint("without lease")));
			expired = lease.configure(run);
			saver.putIfLatest(expired, initial.getId(), next);
		}
		assertThrows(IllegalStateException.class, () -> saver.putIfLatest(expired, next.getId(), checkpoint("stale")));
		assertEquals(next.getId(), saver.get(run).orElseThrow().getId());
	}

	@Test
	void publishedRedisBinarySharesProgressBeforeAndIsIsolatedAfterCutover() throws Exception {
		try (var published = new PublishedCheckpointSaver()) {
			var builder = published.builder("redis.RedisSaver");
			published.configure(builder, "redisson", RedissonClient.class, client);
			var old = published.build(builder);
			var run = thread("bridge");
			published.write(old, "bridge", Map.of("marker", "initial old write"));
			var bridge = RedisSaver.builder().redisson(client).build();
			assertFalse(bridge.managedCheckpointsEnabled());
			assertEquals("initial old write", bridge.get(run).orElseThrow().getState().get("marker"));

			try (var lease = bridge.acquireExecutionLease(run)) {
				bridge.put(lease.configure(run), checkpoint("bridge"));
			}
			var rollback = published.build(builder);
			assertEquals("bridge", published.read(rollback, "bridge", "marker"));
			published.write(rollback, "bridge", Map.of("marker", "rollback"));
			bridge.activateManagedCheckpointWrites();
			published.write(old, "bridge", Map.of("marker", "late old write"));

			assertThrows(IllegalStateException.class, () -> bridge.put(run, checkpoint("stale bridge")));
			var managed = RedisSaver.builder().redisson(client).build();
			assertTrue(managed.managedCheckpointsEnabled());
			assertEquals("rollback", managed.get(run).orElseThrow().getState().get("marker"));
			managed.put(run, checkpoint("managed"));
			assertEquals("managed", managed.get(run).orElseThrow().getState().get("marker"));
			assertEquals("late old write", published.read(rollback, "bridge", "marker"));
		}
	}

	@Test
	void publishedBareStateCanBeReadAndImportedWithoutTouchingLegacyData() throws Exception {
		String generation = UUID.randomUUID().toString();
		String older = UUID.randomUUID().toString();
		String newer = UUID.randomUUID().toString();
		String payload;
		try (var bytes = new ByteArrayOutputStream(); var out = new ObjectOutputStream(bytes)) {
			out.writeInt(2);
			writeBare(out, newer, "latest");
			writeBare(out, older, "older");
			out.flush();
			payload = Base64.getEncoder().encodeToString(bytes.toByteArray());
		}
		var run = thread("legacy");
		client.<String, String>getMap("graph:thread:meta:legacy")
			.putAll(Map.of("thread_id", generation, "is_released", "false"));
		var legacy = client.<String>getBucket("graph:checkpoint:content:" + generation);
		legacy.set(payload);
		RedisSaver.builder().redisson(client).build().activateManagedCheckpointWrites();

		var saver = saver(client);
		var blobs = store(client);
		var compiled = graph().compile(config(saver, blobs));
		assertEquals("checkpoint-v1", compiled.getState(run).state().value("__spring_ai_alibaba_checkpoint_format__").orElseThrow());
		assertEquals("latest", compiled.stream(Map.of(), run.withResume()).blockLast(TIMEOUT)
			.state().value("observed").orElseThrow());
		assertEquals(payload, legacy.get());
		assertTrue(saver.get(run).orElseThrow().hasExternalFormat());

		var storage = saver.checkpointStorage(blobs);
		var page = storage.readHistoryPage(run, null, 1);
		var earlier = storage.readHistoryPage(run, page.nextBeforeSequence(), 10);
		assertTrue(earlier.checkpoints().stream().anyMatch(checkpoint -> older.equals(checkpoint.getId())));
		assertTrue(earlier.checkpoints().stream().anyMatch(checkpoint -> newer.equals(checkpoint.getId())));
	}

	private static void writeBare(ObjectOutputStream out, String id, String value) throws IOException {
		out.writeUTF(id);
		out.writeBoolean(true);
		out.writeUTF("prepare");
		out.writeBoolean(true);
		out.writeUTF("finish");
		StateGraph.DEFAULT_JACKSON_SERIALIZER.writeData(Map.of(LARGE, value, "read", true,
				"__spring_ai_alibaba_checkpoint_format__", "checkpoint-v1"), out);
	}

	@Test
	void preservesTheKnownReleasedLegacyGenerationAcrossThreadNameReuse() throws Exception {
		var run = thread("legacy-archive");
		var inline = RedisSaver.builder().redisson(client).managedCheckpoints(false).build();
		var selected = inline.put(run, checkpoint("old"));
		inline.release(run);
		inline.activateManagedCheckpointWrites();
		var saver = saver(client);
		var storage = saver.checkpointStorage(null);
		assertEquals("old", storage.readForkSource(selected).orElseThrow().getState().get("marker"));
		saver.put(run, checkpoint("new"));
		assertEquals("new", storage.readLatest(run).orElseThrow().getState().get("marker"));
		assertEquals("old", storage.readForkSource(selected).orElseThrow().getState().get("marker"));
		assertEquals(0, saver.pruneArchivedThreads(Duration.ofMillis(1), 10));
	}

	@Test
	void tenMebibyteColdResumeDoesNotGetTheBodyUntilTheKeyIsAccessed() throws Exception {
		var payload = new byte[10 * 1024 * 1024];
		payload[0] = 27;
		payload[payload.length - 1] = 36;
		var run = thread("large");
		graph().compile(config(saver(client), store(client), "finish")).stream(Map.of(LARGE, payload), run).blockLast(TIMEOUT);
		assertEquals(1, count(PREFIX + "body:"));
		var coldClient = newClient();
		try (var monitor = new BodyReads(address, keyPrefix + PREFIX + "body:")) {
			var metrics = new SimpleMeterRegistry();
			var blobs = new RedisCheckpointBlobStore(coldClient, NAMESPACE, metrics, Duration.ofMinutes(5));
			var cold = graph().compile(config(saver(coldClient), blobs, "finish"));
			var output = cold.stream(Map.of(), run.withResume()).blockLast(TIMEOUT).state();
			assertTrue(output.<Boolean>value("done").orElseThrow());
			assertTrue(output.data().keySet().contains(LARGE));
			assertFalse(cold.getStateHistory(run).isEmpty());
			assertEquals(0, metrics.summary("spring.ai.alibaba.checkpoint.resume.blob.reads").totalAmount());
			assertEquals(0, metrics.summary("spring.ai.alibaba.checkpoint.resume.blob.bytes").totalAmount());
			assertEquals(0, monitor.reads());

			assertArrayEquals(payload, cold.getState(run).state().value(LARGE, byte[].class).orElseThrow());
			assertEquals(1, monitor.awaitRead());
			assertEquals(payload.length, metrics.counter("spring.ai.alibaba.checkpoint.blob.read.bytes").count());
		}
		finally {
			coldClient.shutdown();
		}
	}

	@Test
	void overlappingResumesAndStaleLeasesCannotReplaceTheWinner() throws Exception {
		var run = thread("concurrent");
		var writer = saver(client);
		graph().compile(config(writer, store(client), "finish")).stream(Map.of(LARGE, "keep"), run).blockLast(TIMEOUT);
		var initial = writer.get(run).orElseThrow().externalValues().get(LARGE);
		var other = newClient();
		try {
			var successor = saver(other);
			var entered = new CountDownLatch(1);
			var finish = new CountDownLatch(1);
			var calls = new AtomicInteger();
			var graph = new StateGraph().addNode("prepare", (state, config) -> completedFuture(Map.of()))
				.addNode("finish", (state, config) -> CompletableFuture.supplyAsync(() -> {
					calls.incrementAndGet();
					entered.countDown();
					await(finish);
					return Map.of("done", true);
				}))
				.addEdge(START, "prepare").addEdge("prepare", "finish").addEdge("finish", END);
			var noNewOffloads = CompileConfig.builder().saverConfig(SaverConfig.builder().register(writer).build())
				.checkpointBlobStore(store(client)).interruptBefore("finish").build();
			var winner = graph.compile(noNewOffloads).stream(Map.of(), run.withResume()).last().toFuture();
			try {
				assertTrue(entered.await(10, TimeUnit.SECONDS));
				var contender = graph.compile(config(successor, store(other), "finish"));
				assertThrows(IllegalStateException.class, () -> contender.stream(Map.of(), run.withResume()).blockLast(TIMEOUT));
			}
			finally {
				finish.countDown();
			}
			assertTrue(winner.get(10, TimeUnit.SECONDS).state().<Boolean>value("done").orElseThrow());
			assertEquals(1, calls.get());
			assertEquals(initial, writer.get(run).orElseThrow().externalValues().get(LARGE));

			try (var old = writer.acquireExecutionLease(run)) {
				other.getBucket(KeyValueExecutionLease.key("concurrent"), ByteArrayCodec.INSTANCE).delete();
				try (var current = successor.acquireExecutionLease(run)) {
					successor.put(current.configure(run), checkpoint("new owner"));
					assertThrows(IllegalStateException.class, () -> writer.put(old.configure(run), checkpoint("stale")));
				}
			}
			assertEquals("new owner", writer.get(run).orElseThrow().getState().get("marker"));
		}
		finally {
			other.shutdown();
		}
	}

	@Test
	void parentFailurePublishesNeitherTheAlreadyPreparedChildNorItsBlob() throws Exception {
		var saver = saver(client);
		var blobs = store(client);
		var storage = saver.checkpointStorage(blobs);
		var childThread = thread("fork-child");
		var parentThread = thread("fork-parent");
		var child = externalCheckpoint("child-body");
		var before = counts();
		var childWrite = new CheckpointStorage.ForkWrite(storage,
				new CheckpointStorage.Write(childThread, child, Map.of("child-body", new byte[] {1, 2, 3}), 3), true);
		var badParent = new CheckpointStorage.ForkWrite(storage,
				new CheckpointStorage.Write(parentThread, externalCheckpoint("missing-parent-body"), Map.of(), 0), false);
		var failure = assertThrows(IllegalStateException.class, () -> storage.commitFork(List.of(childWrite, badParent)));
		assertTrue(failure.getMessage().contains("missing-parent-body"), failure.getMessage());
		assertEquals(before, counts());
		assertTrue(saver.get(childThread).isEmpty());
		assertThrows(IllegalStateException.class, () -> blobs.get("child-body"));

		var goodParent = new CheckpointStorage.ForkWrite(storage,
				new CheckpointStorage.Write(parentThread, checkpoint("parent"), Map.of(), 0), false);
		storage.commitFork(List.of(childWrite, goodParent));
		assertEquals("parent", saver.get(parentThread).orElseThrow().getState().get("marker"));
		assertArrayEquals(new byte[] {1, 2, 3}, blobs.get("child-body"));
	}

	@Test
	void forksUseTheExactHistoricalChildEvenAfterItIsArchived() throws Exception {
		var saver = saver(client);
		var blobs = store(client);
		var setup = config(saver, blobs);
		var child = graph().compile(CompileConfig.builder(setup).interruptBefore("finish").build());
		var parent = new StateGraph().addNode("sub", child).addEdge(START, "sub").addEdge("sub", END).compile(setup);
		var run = thread("historical");
		assertInstanceOf(InterruptionMetadata.class,
				parent.stream(Map.of(LARGE, "first", "read", true), run).blockLast(TIMEOUT));
		var selected = parent.getState(run).config();
		var childRef = ChildCheckpoint.decode(saver.get(selected).orElseThrow().runtimeData().get(ChildCheckpoint.KEY))
			.orElseThrow();
		assertEquals("first", parent.stream(Map.of(), run.withResume()).blockLast(TIMEOUT).state()
			.value("observed").orElseThrow());
		assertInstanceOf(InterruptionMetadata.class,
				parent.stream(Map.of(LARGE, "second", "read", true), run).blockLast(TIMEOUT));
		var later = ChildCheckpoint.decode(saver.get(run).orElseThrow().runtimeData().get(ChildCheckpoint.KEY)).orElseThrow();
		assertNotEquals(childRef.checkpointId(), later.checkpointId());

		var archive = saver.release(childRef.select(run));
		assertTrue(archive.checkpoints().stream().anyMatch(checkpoint -> checkpoint.getId().equals(childRef.checkpointId())));
		Thread.sleep(5);
		assertEquals(0, saver.pruneArchivedThreads(Duration.ofMillis(1), 10));
		blobs.setDeletionEnabled(true);
		assertEquals(0, collectTwice(blobs));
		var fork = parent.forkState(selected, Map.of(), null);
		assertEquals("first", parent.stream(Map.of(), fork.withResume()).blockLast(TIMEOUT).state()
			.value("observed").orElseThrow());
	}

	@Test
	void observationDoesNotDeleteAndArchivesAndReadLeasesKeepBodiesAlive() throws Exception {
		var saver = saver(client);
		var blobs = store(client);
		var graph = graph().compile(config(saver, blobs, "finish"));
		var run = thread("archive");
		graph.stream(Map.of(LARGE, "protected"), run).blockLast(TIMEOUT);
		var view = graph.getState(run).state();
		assertFalse(saver.release(run).checkpoints().isEmpty());
		blobs.putIfAbsent("orphan", new byte[] {1, 2, 3});
		var observed = blobs.collectGarbage(Duration.ZERO, 100);
		assertFalse(observed.deletionEnabled());
		assertEquals(1, observed.candidates());
		assertEquals(3, observed.candidateBytes());
		assertEquals(2, count(PREFIX + "body:"));
		blobs.setDeletionEnabled(true);
		assertEquals(0, blobs.collectGarbage(Duration.ofDays(1), 100).deleted());
		assertEquals(1, blobs.collectGarbage(Duration.ZERO, 100).deleted());
		assertEquals(1, saver.pruneArchivedThreads(Duration.ofMillis(1), 10));
		assertEquals(0, collectTwice(blobs));
		assertEquals("protected", view.value(LARGE).orElseThrow());
		client.getKeys().getKeysByPattern(PREFIX + "read-lease:*").forEach(key -> client.getBucket(key).delete());
		assertEquals(1, collectTwice(blobs));
		assertEquals(0, count(PREFIX + "body:"));
	}

	@Test
	void publishingRetriesWhenCollectionWinsAgainstItsPreparedDraft() throws Exception {
		var ready = new CountDownLatch(1);
		var proceed = new CountDownLatch(1);
		var body = new byte[] {4, 2};
		var collector = store(client);
		saver(client);
		collector.putIfAbsent("race", body);
		collector.setDeletionEnabled(true);
		assertEquals(0, collector.collectGarbage(Duration.ZERO, 100).deleted());
		var realSender = newClient();
		try {
			var checkpoint = externalCheckpoint("race");
			var sender = blockCommit(realSender, checkpointKey(checkpoint.getId()), ready, proceed);
			var storage = saver(sender).checkpointStorage(store(sender));
			var write = new CheckpointStorage.Write(thread("race"), checkpoint, Map.of("race", body), body.length);
			var publisher = CompletableFuture.runAsync(() -> {
				try {
					storage.commit(write, null);
				}
				catch (Exception ex) {
					throw new IllegalStateException(ex);
				}
			});
			try {
				assertTrue(ready.await(10, TimeUnit.SECONDS));
				assertEquals(1, collector.collectGarbage(Duration.ZERO, 100).deleted());
			}
			finally {
				proceed.countDown();
			}
			publisher.get(15, TimeUnit.SECONDS);
			assertEquals(0, collectTwice(collector));
			assertArrayEquals(body, collector.get("race"));
			assertTrue(saver(client).get(thread("race")).orElseThrow().hasExternalFormat());
		}
		finally {
			realSender.shutdown();
		}
	}

	@Test
	void staleRevisionDoesNotPublishAnExternalBody() throws Exception {
		var storage = saver(client).checkpointStorage(store(client));
		var selected = storage.commit(new CheckpointStorage.Write(thread("revision"), checkpoint("before"), Map.of(), 0), null);
		var stale = storage.readCheckpoint(selected, null).orElseThrow();
		var fresh = storage.readCheckpoint(selected, null).orElseThrow()
			.withStoredState(Map.of("marker", "after"), Map.of(), Map.of(), false);
		storage.commit(new CheckpointStorage.Write(selected, fresh, Map.of(), 0), null);
		var bad = stale.withStoredState(Map.of(), Map.of(), Map.of(LARGE, reference("unused")), true);
		assertThrows(IllegalStateException.class,
				() -> storage.commit(new CheckpointStorage.Write(selected, bad, Map.of("unused", new byte[] {1}), 1), null));
		assertEquals("after", storage.readCheckpoint(selected, null).orElseThrow().getState().get("marker"));
		assertEquals(0, count(PREFIX + "body:"));
	}

	@Test
	void parallelColdForkKeepsCompletedTasksAndDeltaHistory() throws Exception {
		var prepares = new AtomicInteger();
		var siblings = new AtomicInteger();
		var definition = new StateGraph(() -> Map.of("results", new AppendStrategy()))
			.addNode("prepare", (state, config) -> {
				prepares.incrementAndGet();
				return completedFuture(Map.of("prepared", true));
			})
			.addNode("pause", (state, config) -> state.value("paused").isEmpty()
				? completedFuture(new NodePause(InterruptionMetadata.builder("pause", state)
					.interruptionId("approval").build()).withUpdates(Map.of("paused", true)))
				: completedFuture(Map.of("results", "resumed")))
			.addNode("sibling", (state, config) -> {
				siblings.incrementAndGet();
				return completedFuture(Map.of("results", "sibling"));
			})
			.addNode("join", (state, config) -> completedFuture(Map.of()))
			.addEdge(START, "prepare").addEdge(START, "sibling").addEdge("prepare", "pause")
			.addEdge("pause", "join").addEdge("sibling", "join").addEdge("join", END);
		var run = thread("parallel");
		var first = definition.compile(deltaConfig());
		var pause = assertInstanceOf(InterruptionMetadata.class,
				first.stream(Map.of("results", List.of("base")), run).blockLast(TIMEOUT));
		var original = first.getState(run).config();
		var cold = definition.compile(deltaConfig());
		var branch = cold.forkState(original, Map.of(), null);
		var output = cold.stream(Map.of(), RunnableConfig.builder(branch).addHumanFeedback(pause).build())
			.blockLast(TIMEOUT).state();
		assertEquals(List.of("base", "resumed", "sibling"), output.value("results").orElseThrow());
		assertEquals(List.of("base"), cold.getState(original).state().value("results").orElseThrow());
		assertEquals(1, prepares.get());
		assertEquals(1, siblings.get());
	}

	@Test
	void deltaUpdatesAndDeletesRemainReadableWithDeltaWritesDisabled() throws Exception {
		var definition = new StateGraph(() -> Map.of("results", new MessageIdStrategy()))
			.addNode("replace", (state, config) -> completedFuture(Map.of("results", message("a", "changed"))))
			.addNode("remove", (state, config) -> completedFuture(Map.of("results", new RemoveMessage("b"))))
			.addEdge(START, "replace").addEdge("replace", "remove").addEdge("remove", END);
		var run = thread("delta");
		definition.compile(deltaConfig()).stream(Map.of("results", List.of(message("a", "first"), message("b", "gone"))), run)
			.blockLast(TIMEOUT);
		assertTrue(saver(client).get(run).orElseThrow().externalValues().get("results").containsKey("deltaParts"));
		var cold = definition.compile(config(saver(client), store(client)));
		List<Message> restored = cold.getState(run).state().<List<Message>>value("results").orElseThrow();
		assertEquals(List.of("changed"), restored.stream().map(Message::getText).toList());
	}

	@Test
	void managedModeRejectsAutomaticExpiryOfCheckpointKeys() {
		assertThrows(IllegalArgumentException.class, () -> RedisSaver.builder().redisson(client)
			.managedCheckpoints(true).ttl(60, TimeUnit.SECONDS).build());
		assertFalse(RedisSaver.builder().redisson(client).ttl(60, TimeUnit.SECONDS).build().managedCheckpointsEnabled());
	}

	static StateGraph graph() throws Exception {
		return new StateGraph(() -> Map.of(LARGE, new ReplaceStrategy(), "read", new ReplaceStrategy()))
			.addNode("prepare", (state, config) -> completedFuture(Map.of()))
			.addNode("finish", (state, config) -> completedFuture(state.<Boolean>value("read").orElse(false)
				? Map.of("observed", state.value(LARGE).orElseThrow()) : Map.of("done", true)))
			.addEdge(START, "prepare").addEdge("prepare", "finish").addEdge("finish", END);
	}

	static RedisSaver saver(RedissonClient connection) {
		return saver(connection, true);
	}

	private static RedisSaver saver(RedissonClient connection, boolean managed) {
		var saver = RedisSaver.builder().redisson(connection).managedCheckpoints(managed).build();
		assertEquals(managed, saver.managedCheckpointsEnabled());
		return saver;
	}

	static RedisCheckpointBlobStore store(RedissonClient connection) {
		return new RedisCheckpointBlobStore(connection, NAMESPACE, new SimpleMeterRegistry(), Duration.ofMinutes(5));
	}

	static CompileConfig config(RedisSaver saver, RedisCheckpointBlobStore blobs, String... interrupts) {
		return CompileConfig.builder().saverConfig(SaverConfig.builder().register(saver).build())
			.checkpointBlobStore(blobs).externalizeCheckpointKeys(LARGE).interruptBefore(interrupts).build();
	}

	static RunnableConfig thread(String name) {
		return RunnableConfig.builder().threadId(name).build();
	}

	private CompileConfig deltaConfig() {
		return CompileConfig.builder(config(saver(client), store(client))).externalizeCheckpointKeys(LARGE, "results")
			.checkpointDeltaKeys("results").taskCheckpoints(false).build();
	}

	private static Checkpoint checkpoint(String marker) {
		return Checkpoint.builder().nodeId("prepare").nextNodeId("finish").state(Map.of("marker", marker)).build();
	}

	private static Checkpoint externalCheckpoint(String version) {
		return checkpoint(version).withStoredState(Map.of(), Map.of(), Map.of(LARGE, reference(version)), true);
	}

	private static Map<String, String> reference(String version) {
		return Map.of("namespace", NAMESPACE, "version", version, "codec", "bytes-v1");
	}

	private static UserMessage message(String id, String text) {
		return UserMessage.builder().text(text).metadata(Map.of(MessageIdStrategy.MESSAGE_ID, id)).build();
	}

	private long count(String prefix) {
		return client.getKeys().getKeysStreamByPattern(prefix + "*").count();
	}

	private List<Long> counts() {
		return List.of(count(PREFIX + "thread:"), count(PREFIX + "record:"),
				count(RedisCheckpointBlobStore.versionPrefix(NAMESPACE)), count(PREFIX + "body:"));
	}

	private static long collectTwice(RedisCheckpointBlobStore blobs) {
		return blobs.collectGarbage(Duration.ZERO, 100).deleted() + blobs.collectGarbage(Duration.ZERO, 100).deleted();
	}

	// Stop plain put between publishing the new thread_id and clearing is_released.
	private static RedissonClient blockAfterThreadId(RedissonClient client, String metaKey, CountDownLatch mapped,
			CountDownLatch finish) {
		return (RedissonClient) Proxy.newProxyInstance(RedissonClient.class.getClassLoader(),
				new Class<?>[] { RedissonClient.class }, (proxy, method, args) -> {
					Object result = invoke(client, method, args);
					if (result instanceof RMap<?, ?> map && metaKey.equals(args[0])) {
						return Proxy.newProxyInstance(RMap.class.getClassLoader(), new Class<?>[] { RMap.class },
								(ignored, called, supplied) -> {
									Object value = invoke(map, called, supplied);
									if (called.getName().equals("put") && "thread_id".equals(supplied[0])) {
										mapped.countDown();
										await(finish);
									}
									return value;
								});
					}
					return result;
				});
	}

	private static RedissonClient blockCommit(RedissonClient client, String key, CountDownLatch ready, CountDownLatch finish) {
		var first = new AtomicBoolean(true);
		return (RedissonClient) Proxy.newProxyInstance(RedissonClient.class.getClassLoader(),
				new Class<?>[] { RedissonClient.class }, (proxy, method, args) -> {
					Object result = invoke(client, method, args);
					if (result instanceof RScript scripts && method.getName().equals("getScript")) {
						return Proxy.newProxyInstance(RScript.class.getClassLoader(), new Class<?>[] { RScript.class },
								(ignored, called, supplied) -> {
									if (called.getName().equals("eval")
											&& supplied[supplied.length - 2] instanceof List<?> keys
											&& keys.stream().anyMatch(k -> k instanceof byte[] bytes
													? key.equals(new String(bytes, UTF_8)) : key.equals(k))
											&& first.compareAndSet(true, false)) {
										ready.countDown();
										await(finish);
									}
									return invoke(scripts, called, supplied);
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

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(15, TimeUnit.SECONDS)) {
				throw new IllegalStateException("Timed out waiting for the concurrent Redis operation");
			}
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
	}

	private static final class BodyReads implements AutoCloseable {

		private final Socket socket;
		private final AtomicInteger reads = new AtomicInteger();
		private final CountDownLatch recorded = new CountDownLatch(1);
		private final CompletableFuture<Void> monitor;

		BodyReads(String address, String bodyPrefix) throws IOException {
			var endpoint = URI.create(address);
			socket = new Socket(endpoint.getHost(), endpoint.getPort());
			socket.setSoTimeout(35000);
			var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), UTF_8));
			socket.getOutputStream().write("MONITOR\r\n".getBytes(UTF_8));
			assertEquals("+OK", input.readLine());
			monitor = CompletableFuture.runAsync(() -> {
				try {
					for (String line; (line = input.readLine()) != null;) {
						if (line.contains("\"GET\" \"" + bodyPrefix)) {
							reads.incrementAndGet();
							recorded.countDown();
						}
					}
				}
				catch (IOException ex) {
					if (!socket.isClosed()) {
						throw new IllegalStateException("Redis MONITOR stopped", ex);
					}
				}
			});
		}

		int reads() {
			return reads.get();
		}

		int awaitRead() throws InterruptedException {
			assertTrue(recorded.await(5, TimeUnit.SECONDS));
			return reads();
		}

		@Override
		public void close() throws Exception {
			socket.close();
			monitor.get(5, TimeUnit.SECONDS);
		}

	}

}
