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
package com.alibaba.cloud.ai.graph.checkpoint;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.file.FileSystemSaver;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that legacy {@link FileSystemSaver#putIfLatest} serializes concurrent
 * appends across independent saver instances sharing one checkpoint file.
 */
class FileSystemSaverLegacyConcurrencyTest {

	private static final int INSTANCE_COUNT = 4;

	private static final int ROUNDS = 5;

	@TempDir
	Path directory;

	@Test
	@DisabledOnOs(OS.WINDOWS)
	void legacyWriteLockUsesTheSameDirectoryAsTheCheckpoint() throws Exception {
		Path data = Files.createDirectory(directory.resolve("data"));
		Path child = Files.createDirectory(data.resolve("child"));
		Path actual = Files.createDirectory(data.resolve("checkpoints"));
		Path link = Files.createSymbolicLink(directory.resolve("shortcut"), child);
		Path alias = link.resolve("..").resolve("checkpoints");
		assertTrue(Files.isSameFile(alias, actual));
		var saver = FileSystemSaver.builder().targetFolder(alias).managedCheckpoints(false).build();
		var config = RunnableConfig.builder().threadId("alias").build();
		var initial = checkpoint("initial");
		saver.put(config, initial);
		saver.putIfLatest(config, initial.getId(), checkpoint("next"));
		assertTrue(Files.exists(actual.resolve("thread-alias.saver")));
		assertTrue(Files.exists(actual.resolve("thread-alias.wlock")));
	}

	@Test
	@DisabledOnOs(OS.WINDOWS)
	void writeLockFitsWhenTheCheckpointNameIsNearTheFileSystemLimit() throws Exception {
		String id = "a".repeat(232);
		var config = RunnableConfig.builder().threadId(id).build();
		var saver = newSaver();
		var initial = checkpoint("first");
		saver.put(config, initial);
		saver.putIfLatest(config, initial.getId(), checkpoint("second"));
		assertEquals(2, saver.list(config).size());
		saver.release(config);
		assertTrue(Files.exists(directory.resolve("thread-" + id + "-v1.saver")));
		saver.put(config, checkpoint("next"));
		assertTrue(saver.deleteFile(config));
	}

	private FileSystemSaver newSaver() {
		return FileSystemSaver.builder()
			.targetFolder(directory)
			.managedCheckpoints(false)
			.maxCachedThreads(0)
			.build();
	}

	private Checkpoint checkpoint(String label) {
		return Checkpoint.builder().nodeId("node").nextNodeId("next").state(Map.of("label", label)).build();
	}

	@Test
	void concurrentPutIfLatestAcrossInstancesHasSingleWinnerPerRound() throws Exception {
		List<FileSystemSaver> savers = new ArrayList<>();
		for (int i = 0; i < INSTANCE_COUNT; i++) {
			savers.add(newSaver());
		}

		RunnableConfig config = RunnableConfig.builder().threadId("legacy-concurrency").build();
		Checkpoint initial = checkpoint("initial");
		savers.get(0).put(config, initial);
		String expectedBaseId = initial.getId();
		int expectedSize = 1;

		ExecutorService executor = Executors.newFixedThreadPool(INSTANCE_COUNT);
		try {
			for (int round = 0; round < ROUNDS; round++) {
				CyclicBarrier barrier = new CyclicBarrier(INSTANCE_COUNT);
				final String baseId = expectedBaseId;
				List<Future<RunnableConfig>> futures = new ArrayList<>();
				for (int i = 0; i < INSTANCE_COUNT; i++) {
					FileSystemSaver saver = savers.get(i);
					Checkpoint candidate = checkpoint("round-" + round + "-writer-" + i);
					futures.add(executor.submit(() -> {
						barrier.await(10, TimeUnit.SECONDS);
						return saver.putIfLatest(config, baseId, candidate);
					}));
				}

				int successes = 0;
				String winnerId = null;
				for (Future<RunnableConfig> future : futures) {
					try {
						RunnableConfig result = future.get(15, TimeUnit.SECONDS);
						successes++;
						winnerId = result.checkPointId().orElseThrow();
					}
					catch (ExecutionException ex) {
						assertInstanceOf(IllegalStateException.class, ex.getCause());
					}
				}

				assertEquals(1, successes, "exactly one writer must win round " + round);
				expectedSize++;
				List<Checkpoint> history = List.copyOf(savers.get(0).list(config));
				assertEquals(expectedSize, history.size(), "history must grow by exactly one in round " + round);
				assertEquals(winnerId, history.get(0).getId(), "winning checkpoint must be the new latest");
				expectedBaseId = winnerId;
			}
		}
		finally {
			executor.shutdownNow();
			assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
		}

		assertTrue(Files.exists(directory.resolve("thread-legacy-concurrency.wlock")));
	}

	@Test
	void legacyPutIfLatestAcrossJvmRespectsSidecarWriteLockAndRejectsStaleBase() throws Exception {
		String threadId = "cross-jvm-legacy";
		RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
		FileSystemSaver parentSaver = newSaver();
		Checkpoint initial = checkpoint("initial");
		parentSaver.put(config, initial);
		String baseId = initial.getId();
		assertEquals(1, parentSaver.list(config).size());

		Path lockPath = directory.toRealPath().resolve("thread-" + threadId + ".wlock");

		Process firstChild = null;
		Process staleChild = null;
		try {
			try (FileChannel lockChannel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
					FileLock heldLock = lockChannel.lock()) {
				Path ready = directory.resolve("first-child-ready");
				Path success = directory.resolve("first-child-success");
				firstChild = startChild(baseId, "cross-jvm-append", ready, success, "first-child.log");

				waitForFile(ready);
				assertFalse(firstChild.waitFor(1500, TimeUnit.MILLISECONDS),
						() -> "child must block on the write lock while parent holds FileLock:\n" + readLog("first-child.log"));
				assertFalse(Files.exists(success));
				assertEquals(1, parentSaver.list(config).size());
			}

			assertTrue(firstChild.waitFor(20, TimeUnit.SECONDS),
					() -> "child did not finish after the write lock release:\n" + readLog("first-child.log"));
			assertEquals(0, firstChild.exitValue(), () -> readLog("first-child.log"));
			assertTrue(Files.exists(directory.resolve("first-child-success")));
			List<Checkpoint> afterAppend = List.copyOf(parentSaver.list(config));
			assertEquals(2, afterAppend.size());
			assertEquals("cross-jvm-append", afterAppend.get(0).getState().get("label"));
			String appendedId = afterAppend.get(0).getId();

			Path staleReady = directory.resolve("stale-child-ready");
			Path staleSuccess = directory.resolve("stale-child-success");
			staleChild = startChild(baseId, "stale-append", staleReady, staleSuccess, "stale-child.log");
			assertTrue(staleChild.waitFor(20, TimeUnit.SECONDS),
					() -> "stale child did not finish:\n" + readLog("stale-child.log"));
			assertEquals(42, staleChild.exitValue(), () -> readLog("stale-child.log"));
			assertFalse(Files.exists(staleSuccess));

			List<Checkpoint> afterStale = List.copyOf(parentSaver.list(config));
			assertEquals(2, afterStale.size());
			assertEquals(appendedId, afterStale.get(0).getId());
			assertEquals("cross-jvm-append", afterStale.get(0).getState().get("label"));
		}
		finally {
			stopProcess(firstChild);
			stopProcess(staleChild);
		}
	}

	private Process startChild(String expectedId, String label, Path ready, Path success, String logName)
			throws IOException {
		String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
		String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
		return new ProcessBuilder(java, "-cp", classpath, ChildProcess.class.getName(), directory.toString(),
				expectedId, label, ready.getFileName().toString(), success.getFileName().toString())
			.redirectErrorStream(true)
			.redirectOutput(directory.resolve(logName).toFile())
			.start();
	}

	private String readLog(String logName) {
		try {
			Path log = directory.resolve(logName);
			return Files.exists(log) ? Files.readString(log) : "<no log yet>";
		}
		catch (IOException ex) {
			return "<failed to read log: " + ex.getMessage() + ">";
		}
	}

	private static void waitForFile(Path file) throws InterruptedException {
		long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		while (!Files.exists(file) && System.nanoTime() < end) {
			Thread.sleep(20);
		}
		assertTrue(Files.exists(file), () -> "Timed out waiting for " + file);
	}

	private static void stopProcess(Process process) throws InterruptedException {
		if (process != null && process.isAlive()) {
			process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
		}
	}

	public static class ChildProcess {

		private static final Logger log = LoggerFactory.getLogger(ChildProcess.class);

		public static void main(String[] args) throws Exception {
			Path targetFolder = Path.of(args[0]);
			String expectedId = args[1];
			String label = args[2];
			Path ready = targetFolder.resolve(args[3]);
			Path success = targetFolder.resolve(args[4]);
			FileSystemSaver saver = FileSystemSaver.builder()
				.targetFolder(targetFolder)
				.managedCheckpoints(false)
				.maxCachedThreads(0)
				.build();
			RunnableConfig config = RunnableConfig.builder().threadId("cross-jvm-legacy").build();
			Checkpoint candidate = Checkpoint.builder()
				.nodeId("node")
				.nextNodeId("next")
				.state(Map.of("label", label))
				.build();
			Files.createFile(ready);
			try {
				saver.putIfLatest(config, expectedId, candidate);
			}
			catch (IllegalStateException ex) {
				log.info("Guard rejected stale checkpoint: {}", ex.getMessage());
				System.exit(42);
				return;
			}
			Files.createFile(success);
		}

	}

}
