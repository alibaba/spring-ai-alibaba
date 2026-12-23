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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.PREFIX;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.bytes;
import static com.alibaba.cloud.ai.graph.checkpoint.savers.keyvalue.CheckpointKeyValueDatabase.text;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledOnOs({ OS.LINUX, OS.MAC, OS.WINDOWS })
class FileCheckpointCrashTest {

	private static final String PARENT = PREFIX + "state:parent";

	private static final String CHILD = PREFIX + "state:child";

	private static final String BODY = PREFIX + "body:test";

	private static final Duration TIMEOUT = Duration.ofSeconds(20);

	@TempDir
	Path directory;

	@Test
	void crashBeforeManifestRenameKeepsAllOfTheOldGeneration() throws Exception {
		publish(new FileCheckpointDatabase(directory), "old");
		crashAt("BEFORE_RENAME");
		assertEquals(List.of("old", "old", "old"), read(new FileCheckpointDatabase(directory)));
		assertEquals(3, payloadCount());
	}

	@Test
	void crashAfterManifestRenameExposesAllOfTheNewGeneration() throws Exception {
		publish(new FileCheckpointDatabase(directory), "old");
		crashAt("AFTER_RENAME");
		assertEquals(List.of("new", "new", "new"), read(new FileCheckpointDatabase(directory)));
		assertEquals(3, payloadCount());
	}

	@Test
	void interruptDuringLeaseRemovalDoesNotStrandTheThread() {
		var interruptWrite = new AtomicBoolean();
		var database = new FileCheckpointDatabase(directory, point -> {
			if (point == FileCheckpointDatabase.PublishPoint.BEFORE_RENAME && interruptWrite.getAndSet(false)) {
				Thread.currentThread().interrupt();
				throw new UncheckedIOException(new ClosedByInterruptException());
			}
		});
		var lease = new KeyValueExecutionLease(this, database, "order");
		interruptWrite.set(true);
		try {
			lease.close();
			assertTrue(Thread.currentThread().isInterrupted());
		}
		finally {
			Thread.interrupted();
		}
		try (var retry = new KeyValueExecutionLease(this, new FileCheckpointDatabase(directory), "order")) {
			assertThrows(IllegalStateException.class, () -> new KeyValueExecutionLease(this, database, "order"));
		}
	}

	@Test
	void aMissingManifestCannotTriggerDeletionOfExistingPayloads() throws Exception {
		publish(new FileCheckpointDatabase(directory), "committed");
		Files.move(directory.resolve(".managed-checkpoints/manifest.json"), directory.resolve("preserved-manifest"));
		assertThrows(UncheckedIOException.class, () -> new FileCheckpointDatabase(directory));
		assertEquals(3, payloadCount());
	}

	@Test
	void aSecondProcessCannotReadOrPublishWhileTheFirstHoldsTheDirectoryLock() throws Exception {
		var database = new FileCheckpointDatabase(directory);
		publish(database, "old");
		var process = start("hold");
		try {
			waitForFile(directory.resolve("lock-held"));
			var started = new CountDownLatch(1);
			var writer = CompletableFuture.supplyAsync(() -> {
				started.countDown();
				var generation = read(database);
				publish(database, "next");
				return generation;
			});
			assertTrue(started.await(10, TimeUnit.SECONDS));
			assertThrows(TimeoutException.class, () -> writer.get(200, TimeUnit.MILLISECONDS));
			Files.createFile(directory.resolve("continue"));
			assertEquals(0, exit(process));
			assertEquals(List.of("new", "new", "new"), writer.get(10, TimeUnit.SECONDS));
			assertEquals(List.of("next", "next", "next"), read(database));
		}
		finally {
			stop(process);
		}
	}

	private void crashAt(String point) throws Exception {
		var process = start(point);
		try {
			assertEquals(71, exit(process));
		}
		finally {
			stop(process);
		}
	}

	private long payloadCount() throws IOException {
		try (var files = Files.list(directory.resolve(".managed-checkpoints"))) {
			return files.filter(path -> path.getFileName().toString().endsWith(".bin")).count();
		}
	}

	private Process start(String action) throws IOException {
		String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
		String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
		return new ProcessBuilder(java, "-cp", classpath, ChildProcess.class.getName(), directory.toString(), action)
			.redirectErrorStream(true)
			.redirectOutput(directory.resolve("child.log").toFile())
			.start();
	}

	private int exit(Process process) throws Exception {
		assertTrue(process.waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS));
		int code = process.exitValue();
		if (code != 0 && code != 71) {
			throw new AssertionError(Files.readString(directory.resolve("child.log")));
		}
		return code;
	}

	private static void stop(Process process) throws InterruptedException {
		if (process.isAlive()) {
			process.destroyForcibly().waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
		}
	}

	private static void publish(FileCheckpointDatabase database, String label) {
		database.transaction(tx -> {
			tx.put(PARENT, bytes(label));
			tx.put(CHILD, bytes(label));
			tx.put(BODY, bytes(label));
			return null;
		});
	}

	private static List<String> read(FileCheckpointDatabase database) {
		return database.transaction(tx -> List.of(text(tx.get(PARENT)), text(tx.get(CHILD)), text(tx.get(BODY))));
	}

	private static void waitForFile(Path file) throws InterruptedException {
		long end = System.nanoTime() + TIMEOUT.toNanos();
		while (!Files.exists(file) && System.nanoTime() < end) {
			Thread.sleep(20);
		}
		assertTrue(Files.exists(file), () -> "Timed out waiting for " + file);
	}

	public static class ChildProcess {

		public static void main(String[] args) {
			Path directory = Path.of(args[0]);
			String action = args[1];
			var database = new FileCheckpointDatabase(directory, point -> {
				if (point.name().equals(action)) {
					Runtime.getRuntime().halt(71);
				}
				if (point == FileCheckpointDatabase.PublishPoint.BEFORE_RENAME && "hold".equals(action)) {
					try {
						Files.createFile(directory.resolve("lock-held"));
						waitForFile(directory.resolve("continue"));
					}
					catch (Exception ex) {
						throw new AssertionError(ex);
					}
				}
			});
			publish(database, "new");
		}

	}

}
