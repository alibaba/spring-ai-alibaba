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
package com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue;

import com.alibaba.cloud.ai.graph.action.NodePause;
import com.alibaba.cloud.ai.graph.checkpoint.ChildCheckpoint;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointBlobs.Reference;
import com.alibaba.cloud.ai.graph.checkpoint.CheckpointStorage;
import com.alibaba.cloud.ai.graph.checkpoint.ManagedCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.file.FileSystemSaver;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.io.IOException;
import java.io.ObjectOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static java.util.concurrent.CompletableFuture.completedFuture;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LocalManagedCheckpointTest {

	private static final String LARGE = "large";

	private static final String NAMESPACE = "contract";

	private static final Duration TIMEOUT = Duration.ofSeconds(20);

	@TempDir
	Path directory;

	@Test
	void releasedBareStateIsReadAndImportedWithoutRewritingLegacyFiles() throws Exception {
		var run = thread("legacy");
		String latest = UUID.randomUUID().toString();
		String older = UUID.randomUUID().toString();
		var file = directory.resolve("thread-legacy.saver");
		try (var output = new ObjectOutputStream(Files.newOutputStream(file))) {
			output.writeInt(2);
			writeBare(output, latest, "latest");
			writeBare(output, older, "older");
		}
		var legacyBytes = Files.readAllBytes(file);
		var backup = Files.copy(file, directory.resolve("thread-legacy-v1.saver"));
		FileSystemSaver.builder().targetFolder(directory).build().activateManagedCheckpointWrites();
		var saver = saver(true);
		var compiled = graph().compile(config(saver, blobs(saver)));
		assertEquals("checkpoint-v1",
				compiled.getState(run).state().value("__spring_ai_alibaba_checkpoint_format__").orElseThrow());
		assertEquals("latest",
				compiled.stream(Map.of(), run.withResume()).blockLast(TIMEOUT).state().value("observed").orElseThrow());

		var cold = saver(true);
		assertTrue(cold.get(run).orElseThrow().hasExternalFormat());
		var storage = cold.checkpointStorage(blobs(cold));
		var first = storage.readHistoryPage(run, null, 1);
		var earlier = storage.readHistoryPage(run, first.nextBeforeSequence(), 10);
		assertTrue(earlier.checkpoints().stream().anyMatch(checkpoint -> older.equals(checkpoint.getId())));
		assertTrue(earlier.checkpoints().stream().anyMatch(checkpoint -> latest.equals(checkpoint.getId())));
		assertArrayEquals(legacyBytes, Files.readAllBytes(file));
		assertArrayEquals(legacyBytes, Files.readAllBytes(backup));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void historyCursorDoesNotCrossReleasedGenerations(boolean files) throws Exception {
		var saver = saver(files);
		var run = thread("reused");
		var storage = saver.checkpointStorage(null);
		for (String marker : List.of("a1", "a2", "a3")) {
			storage.commit(new CheckpointStorage.Write(run, checkpoint(marker), Map.of(), 0), null);
		}
		var first = storage.readHistoryPage(run, null, 1);
		assertEquals("a3", first.checkpoints().get(0).getState().get("marker"));
		assertNotNull(first.nextBeforeSequence());

		storage.commit(new CheckpointStorage.Write(run, checkpoint("a4"), Map.of(), 0), null);
		var earlier = storage.readHistoryPage(run, first.nextBeforeSequence(), 10);
		assertEquals(List.of("a2", "a1"),
				earlier.checkpoints().stream().map(cp -> cp.getState().get("marker")).toList());

		saver.release(run);
		var reopened = files ? saver(true).checkpointStorage(null) : storage;
		assertTrue(reopened.readHistoryPage(run, first.nextBeforeSequence(), 10).checkpoints().isEmpty());

		for (String marker : List.of("b1", "b2")) {
			reopened.commit(new CheckpointStorage.Write(run, checkpoint(marker), Map.of(), 0), null);
		}
		var newFirst = reopened.readHistoryPage(run, null, 1);
		assertEquals("b2", newFirst.checkpoints().get(0).getState().get("marker"));
		assertNotNull(newFirst.nextBeforeSequence());
		var newEarlier = reopened.readHistoryPage(run, newFirst.nextBeforeSequence(), 10);
		assertEquals(List.of("b1"), newEarlier.checkpoints().stream().map(cp -> cp.getState().get("marker")).toList());

		var stale = reopened.readHistoryPage(run, first.nextBeforeSequence(), 10);
		assertEquals(List.of(), stale.checkpoints().stream().map(cp -> cp.getState().get("marker")).toList());
		assertNull(stale.nextBeforeSequence());
	}

	@Test
	void tenMebibyteColdResumeCanRunWithoutPermissionToReadTheBodyFile() throws Exception {
		var payload = new byte[10 * 1024 * 1024];
		payload[0] = 27;
		payload[payload.length - 1] = 36;
		var run = thread("large");
		var first = saver(true);
		graph().compile(config(first, blobs(first), "finish")).stream(Map.of(LARGE, payload), run).blockLast(TIMEOUT);

		var storagePath = directory.resolve(".managed-checkpoints");
		var manifest = new ObjectMapper().readTree(storagePath.resolve("manifest.json").toFile());
		var bodies = new ArrayList<Path>();
		var entries = manifest.fields();
		while (entries.hasNext()) {
			var entry = entries.next();
			if (entry.getKey().startsWith(CheckpointKeyValueDatabase.PREFIX + "body:")) {
				bodies.add(storagePath.resolve(entry.getValue().get("payload").asText()));
			}
		}
		assertEquals(1, bodies.size());
		var body = bodies.get(0);
		var permissions = Files.getPosixFilePermissions(body);
		var metrics = new SimpleMeterRegistry();
		var second = (FileSystemSaver) saver(true);
		var cold = graph()
			.compile(config(second, second.checkpointBlobStore(NAMESPACE, metrics, Duration.ofMinutes(3)), "finish"));
		try {
			Files.setPosixFilePermissions(body, PosixFilePermissions.fromString("---------"));
			var result = cold.stream(Map.of(), run.withResume()).blockLast(TIMEOUT).state();
			assertTrue(result.<Boolean>value("done").orElseThrow());
			assertTrue(result.data().keySet().contains(LARGE));
			assertFalse(cold.getStateHistory(run).isEmpty());
			assertEquals(1, metrics.summary("spring.ai.alibaba.checkpoint.resume.blob.reads").count());
			assertEquals(0, metrics.summary("spring.ai.alibaba.checkpoint.resume.blob.reads").totalAmount());
			assertEquals(0, metrics.summary("spring.ai.alibaba.checkpoint.resume.blob.bytes").totalAmount());
			assertEquals(0, metrics.counter("spring.ai.alibaba.checkpoint.blob.read.bytes").count());
		}
		finally {
			Files.setPosixFilePermissions(body, permissions);
		}
		assertArrayEquals(payload, cold.getState(run).state().value(LARGE, byte[].class).orElseThrow());
		assertEquals(payload.length, metrics.counter("spring.ai.alibaba.checkpoint.blob.read.bytes").count());
	}

	@Test
	void overlappingResumesAndClosedLeaseCannotWriteAcrossFileInstances() throws Exception {
		var run = thread("concurrent");
		var first = saver(true);
		var second = saver(true);
		var entered = new CountDownLatch(1);
		var finish = new CountDownLatch(1);
		var calls = new AtomicInteger();
		var definition = new StateGraph().addNode("prepare", (state, config) -> completedFuture(Map.of()))
			.addNode("finish", (state, config) -> CompletableFuture.supplyAsync(() -> {
				calls.incrementAndGet();
				entered.countDown();
				await(finish);
				return Map.of("done", true);
			}))
			.addEdge(START, "prepare")
			.addEdge("prepare", "finish")
			.addEdge("finish", END);
		definition.compile(config(first, blobs(first), "finish")).stream(Map.of(), run).blockLast(TIMEOUT);
		var leader = definition.compile(config(first, blobs(first)));
		var competitor = definition.compile(config(second, blobs(second)));
		var pending = leader.stream(Map.of(), run.withResume()).last().toFuture();
		try {
			assertTrue(entered.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
			assertThrows(IllegalStateException.class,
					() -> competitor.stream(Map.of(), run.withResume()).blockLast(TIMEOUT));
		}
		finally {
			finish.countDown();
		}
		assertTrue(pending.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS).state().<Boolean>value("done").orElseThrow());
		assertEquals(1, calls.get());

		var storage = first.checkpointStorage(null);
		var lease = first.acquireExecutionLease(run);
		var fenced = lease.configure(run);
		lease.close();
		try (var winner = second.acquireExecutionLease(run)) {
			second.checkpointStorage(null)
				.commit(new CheckpointStorage.Write(winner.configure(run), checkpoint("winner"), Map.of(), 0), null);
			assertThrows(IllegalStateException.class,
					() -> storage.commit(new CheckpointStorage.Write(fenced, checkpoint("stale"), Map.of(), 0), null));
		}
		assertEquals("winner", second.get(run).orElseThrow().getState().get("marker"));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void aParentFailureDoesNotPublishTheChildOrItsBody(boolean files) throws Exception {
		var first = saver(files);
		var second = files ? saver(true) : first;
		var bodyStore = blobs(first);
		var childStorage = first.checkpointStorage(bodyStore);
		var parentStorage = second.checkpointStorage(blobs(second));
		var childThread = thread("child");
		var parentThread = thread("parent");
		var child = new CheckpointStorage.ForkWrite(childStorage, new CheckpointStorage.Write(childThread,
				externalCheckpoint("child-body"), Map.of("child-body", new byte[] { 1 }), 1), true);
		var broken = new CheckpointStorage.ForkWrite(parentStorage,
				new CheckpointStorage.Write(parentThread, externalCheckpoint("missing-parent-body"), Map.of(), 0),
				false);
		assertThrows(IllegalStateException.class, () -> parentStorage.commitFork(List.of(child, broken)));
		assertTrue(first.get(childThread).isEmpty());
		assertTrue(second.get(parentThread).isEmpty());
		assertThrows(IllegalStateException.class, () -> bodyStore.get("child-body"));
		assertEquals(0, bodyStore.collectGarbage(Duration.ZERO, 10).candidates());

		var parent = new CheckpointStorage.ForkWrite(parentStorage,
				new CheckpointStorage.Write(parentThread, checkpoint("parent"), Map.of(), 0), false);
		parentStorage.commitFork(List.of(child, parent));
		assertEquals("parent", second.get(parentThread).orElseThrow().getState().get("marker"));
		assertArrayEquals(new byte[] { 1 }, bodyStore.get("child-body"));
	}

	@Test
	void fileGcCountsAcrossBatchesAndRespectsBodyReferencesAndPins() throws Exception {
		var saver = saver(true);
		var blobs = blobs(saver);
		var storage = (KeyValueCheckpointStorage) saver.checkpointStorage(blobs);
		var database = storage.database();
		for (int i = 0; i < 70; i++) {
			blobs.putIfAbsent("orphan-" + i, new byte[] { 1 });
		}
		var run = thread("retained");
		storage.commit(new CheckpointStorage.Write(run, externalCheckpoint("retained"),
				Map.of("retained", new byte[] { 2 }), 1), null);
		blobs.putIfAbsent("pinned", new byte[7]);
		try (var lease = blobs.viewLease()) {
			database.transaction(tx -> {
				lease.pin(tx, List.of(new Reference(NAMESPACE, "pinned")));
				return null;
			});

			var observed = blobs.collectGarbage(Duration.ZERO, 70);
			assertFalse(observed.deletionEnabled());
			assertEquals(70, observed.candidates());
			assertEquals(70, observed.candidateBytes());
			assertEquals(0, observed.deleted());

			blobs.setDeletionEnabled(true);
			var swept = blobs.collectGarbage(Duration.ZERO, 1);
			assertEquals(70, swept.candidates());
			assertEquals(1, swept.deleted());
			assertEquals(1, swept.deletedBytes());
			assertArrayEquals(new byte[] { 2 }, blobs.get("retained"));
			assertArrayEquals(new byte[7], blobs.get("pinned"));

			for (String key : database.scan(CheckpointKeyValueDatabase.PREFIX + "read-lease:")) {
				database.releaseLease(key, database.transaction(tx -> tx.get(key)));
			}
			blobs.setDeletionEnabled(false);
			var expired = blobs.collectGarbage(Duration.ZERO, 1);
			assertEquals(70, expired.candidates());
			assertEquals(76, expired.candidateBytes());
			assertEquals(0, expired.deleted());
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void gcOnlyObservesUntilEnabledAndPreservesArchivedAndPinnedBodies(boolean files) throws Exception {
		var writer = saver(files);
		var reader = files ? saver(true) : writer;
		var store = blobs(writer);
		var run = thread("gc");
		var selected = writer.checkpointStorage(store)
			.commit(new CheckpointStorage.Write(run, externalCheckpoint("live"), Map.of("live", new byte[] { 7 }), 1),
					null);
		writer.release(run);
		store.putIfAbsent("orphan", new byte[] { 9 });
		var collector = blobs(reader);
		var observed = collector.collectGarbage(Duration.ZERO, 10);
		assertFalse(observed.deletionEnabled());
		assertEquals(1, observed.candidates());
		assertEquals(0, collector.collectGarbage(Duration.ZERO, 10).deleted());
		assertArrayEquals(new byte[] { 9 }, store.get("orphan"));

		var snapshot = reader.checkpointStorage(collector).readForkSource(selected).orElseThrow();
		collector.setDeletionEnabled(true);
		assertEquals(1, store.collectGarbage(Duration.ZERO, 10).deleted());
		assertArrayEquals(new byte[] { 7 }, store.get("live"));
		Thread.sleep(5);
		assertEquals(1, reader.checkpointStorage(collector).pruneArchivedThreads(Duration.ofMillis(1), 10));
		assertEquals(0, collectTwice(store));
		assertTrue(snapshot.hasExternalFormat());
		assertArrayEquals(new byte[] { 7 }, store.get("live"));
		var database = ((KeyValueCheckpointStorage) writer.checkpointStorage(store)).database();
		for (String key : database.scan(CheckpointKeyValueDatabase.PREFIX + "read-lease:")) {
			// Simulate expiry without waiting for the real snapshot window.
			database.transaction(tx -> {
				tx.remove(key);
				return null;
			});
		}
		assertEquals(1, collectTwice(store));
		assertThrows(IllegalStateException.class, () -> store.get("live"));
	}

	@Test
	void fileArchivePruneChecksAllBatchesBeforeDeletingOldest() {
		var storage = (KeyValueCheckpointStorage) saver(true).checkpointStorage(null);
		var database = storage.database();
		String prefix = CheckpointKeyValueDatabase.PREFIX + "archive:";
		long now = database.nowMillis();
		database.transaction(tx -> {
			for (int i = 0; i < 70; i++) {
				String generation = "archive-" + i;
				long age = i == 0 ? 2 : (i == 69 ? 3 : 0);
				tx.put(prefix + CheckpointKeyValueDatabase.component(generation),
						Map.of("generation", generation, "archivedAt", now - Duration.ofDays(age).toMillis()));
			}
			return null;
		});
		var keys = new ArrayList<String>();
		database.scan(prefix).forEach(keys::add);
		assertEquals(70, keys.size());

		assertEquals(1, storage.pruneArchivedThreads(Duration.ofDays(1), 1));
		var remaining = new ArrayList<String>();
		database.scan(prefix).forEach(remaining::add);
		keys.remove(prefix + CheckpointKeyValueDatabase.component("archive-69"));
		assertEquals(new HashSet<>(keys), new HashSet<>(remaining));

		assertEquals(1, storage.pruneArchivedThreads(Duration.ofDays(1), 1));
		assertEquals(0, storage.pruneArchivedThreads(Duration.ofDays(1), 1));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void forksUseTheExactHistoricalChildEvenAfterItIsArchived(boolean files) throws Exception {
		var saver = saver(files);
		var blobs = blobs(saver);
		var setup = config(saver, blobs);
		var child = graph().compile(CompileConfig.builder(setup).interruptBefore("finish").build());
		var parent = new StateGraph().addNode("sub", child).addEdge(START, "sub").addEdge("sub", END).compile(setup);
		var run = thread("historical");
		assertInstanceOf(InterruptionMetadata.class,
				parent.stream(Map.of(LARGE, "first", "read", true), run).blockLast(TIMEOUT));
		var selected = parent.getState(run).config();
		var childRef = ChildCheckpoint.decode(saver.get(selected).orElseThrow().runtimeData().get(ChildCheckpoint.KEY))
			.orElseThrow();
		assertEquals("first",
				parent.stream(Map.of(), run.withResume()).blockLast(TIMEOUT).state().value("observed").orElseThrow());
		assertInstanceOf(InterruptionMetadata.class,
				parent.stream(Map.of(LARGE, "second", "read", true), run).blockLast(TIMEOUT));
		var later = ChildCheckpoint.decode(saver.get(run).orElseThrow().runtimeData().get(ChildCheckpoint.KEY))
			.orElseThrow();
		assertNotEquals(childRef.checkpointId(), later.checkpointId());

		var archive = saver.release(childRef.select(run));
		assertTrue(archive.checkpoints()
			.stream()
			.anyMatch(checkpoint -> checkpoint.getId().equals(childRef.checkpointId())));
		Thread.sleep(5);
		assertEquals(0, saver.checkpointStorage(blobs).pruneArchivedThreads(Duration.ofMillis(1), 10));
		blobs.setDeletionEnabled(true);
		assertEquals(0, collectTwice(blobs));
		var restoredSaver = files ? saver(true) : saver;
		var restored = config(restoredSaver, blobs(restoredSaver));
		var coldChild = graph().compile(CompileConfig.builder(restored).interruptBefore("finish").build());
		var coldParent = new StateGraph().addNode("sub", coldChild)
			.addEdge(START, "sub")
			.addEdge("sub", END)
			.compile(restored);
		var fork = coldParent.forkState(selected, Map.of(), null);
		assertEquals("first",
				coldParent.stream(Map.of(), fork.withResume())
					.blockLast(TIMEOUT)
					.state()
					.value("observed")
					.orElseThrow());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void managedResumeAcceptsAReplacementForAnUntrackedValue(boolean files) throws Exception {
		var first = saver(files);
		var second = files ? saver(true) : first;
		var initial = new Object();
		var resumed = new Object();
		var prepared = new AtomicInteger();
		var definition = new StateGraph().addNode("prepare", (state, run) -> {
			assertSame(initial, state.value("context").orElseThrow());
			prepared.incrementAndGet();
			return completedFuture(Map.of());
		}).addNode("finish", (state, run) -> {
			assertSame(resumed, state.value("context").orElseThrow());
			return completedFuture(Map.of("done", true));
		}).addEdge(START, "prepare").addEdge("prepare", "finish").addEdge("finish", END);
		var run = thread("untracked");
		definition.compile(
				CompileConfig.builder(config(first, blobs(first), "finish")).untrackedCheckpointKeys("context").build())
			.stream(Map.of("context", initial, LARGE, "stored"), run)
			.blockLast(TIMEOUT);
		assertFalse(second.get(run).orElseThrow().getState().containsKey("context"));
		var cold = definition
			.compile(CompileConfig.builder(config(second, blobs(second))).untrackedCheckpointKeys("context").build());
		var output = cold.stream(Map.of("context", resumed), run.withResume()).blockLast(TIMEOUT);
		assertTrue(output.state().<Boolean>value("done").orElseThrow());
		assertEquals(1, prepared.get());
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void parallelColdForkKeepsCompletedTasksAndDeltaHistory(boolean files) throws Exception {
		var prepares = new AtomicInteger();
		var siblings = new AtomicInteger();
		var definition = new StateGraph(() -> Map.of("results", new AppendStrategy()))
			.addNode("prepare", (state, config) -> {
				prepares.incrementAndGet();
				return completedFuture(Map.of("prepared", true));
			})
			.addNode("pause",
					(state, config) -> state.value("paused").isEmpty() ? completedFuture(new NodePause(
							InterruptionMetadata.builder("pause", state).interruptionId("approval").build())
						.withUpdates(Map.of("paused", true))) : completedFuture(Map.of("results", "resumed")))
			.addNode("sibling", (state, config) -> {
				siblings.incrementAndGet();
				return completedFuture(Map.of("results", "sibling"));
			})
			.addNode("join", (state, config) -> completedFuture(Map.of()))
			.addEdge(START, "prepare")
			.addEdge(START, "sibling")
			.addEdge("prepare", "pause")
			.addEdge("pause", "join")
			.addEdge("sibling", "join")
			.addEdge("join", END);
		var run = thread("parallel");
		var saver = saver(files);
		var first = definition.compile(deltaConfig(saver));
		var pause = assertInstanceOf(InterruptionMetadata.class,
				first.stream(Map.of("results", List.of("base")), run).blockLast(TIMEOUT));
		var original = first.getState(run).config();
		var cold = definition.compile(deltaConfig(files ? saver(true) : saver));
		var branch = cold.forkState(original, Map.of(), null);
		var output = cold.stream(Map.of(), RunnableConfig.builder(branch).addHumanFeedback(pause).build())
			.blockLast(TIMEOUT)
			.state();
		assertEquals(List.of("base", "resumed", "sibling"), output.value("results").orElseThrow());
		assertEquals(List.of("base"), cold.getState(original).state().value("results").orElseThrow());
		assertEquals(1, prepares.get());
		assertEquals(1, siblings.get());
	}

	private static void writeBare(ObjectOutputStream out, String id, String value) throws IOException {
		out.writeUTF(id);
		out.writeBoolean(true);
		out.writeUTF("prepare");
		out.writeBoolean(true);
		out.writeUTF("finish");
		StateGraph.DEFAULT_JACKSON_SERIALIZER.writeData(
				Map.of(LARGE, value, "read", true, "__spring_ai_alibaba_checkpoint_format__", "checkpoint-v1"), out);
	}

	private static StateGraph graph() throws Exception {
		return new StateGraph(() -> Map.of(LARGE, new ReplaceStrategy(), "read", new ReplaceStrategy()))
			.addNode("prepare", (state, config) -> completedFuture(Map.of()))
			.addNode("finish",
					(state, config) -> completedFuture(state.<Boolean>value("read").orElse(false)
							? Map.of("observed", state.value(LARGE).orElseThrow()) : Map.of("done", true)))
			.addEdge(START, "prepare")
			.addEdge("prepare", "finish")
			.addEdge("finish", END);
	}

	private ManagedCheckpointSaver saver(boolean files) {
		assumeTrue(!files || directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
		return files ? FileSystemSaver.builder().targetFolder(directory).managedCheckpoints(true).build()
				: MemorySaver.builder().managedCheckpoints(true).build();
	}

	private static LocalCheckpointBlobStore blobs(ManagedCheckpointSaver saver) {
		if (saver instanceof FileSystemSaver files) {
			return files.checkpointBlobStore(NAMESPACE);
		}
		return ((MemorySaver) saver).checkpointBlobStore(NAMESPACE);
	}

	private static CompileConfig config(ManagedCheckpointSaver saver, LocalCheckpointBlobStore store,
			String... interrupts) {
		return CompileConfig.builder()
			.saverConfig(SaverConfig.builder().register(saver).build())
			.checkpointBlobStore(store)
			.externalizeCheckpointKeys(LARGE)
			.interruptBefore(interrupts)
			.build();
	}

	private static RunnableConfig thread(String name) {
		return RunnableConfig.builder().threadId(name).build();
	}

	private static CompileConfig deltaConfig(ManagedCheckpointSaver saver) {
		return CompileConfig.builder(config(saver, blobs(saver)))
			.externalizeCheckpointKeys(LARGE, "results")
			.checkpointDeltaKeys("results")
			.taskCheckpoints(false)
			.build();
	}

	private static long collectTwice(LocalCheckpointBlobStore store) {
		return store.collectGarbage(Duration.ZERO, 10).deleted() + store.collectGarbage(Duration.ZERO, 10).deleted();
	}

	private static void await(CountDownLatch latch) {
		try {
			assertTrue(latch.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new AssertionError(ex);
		}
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

}
