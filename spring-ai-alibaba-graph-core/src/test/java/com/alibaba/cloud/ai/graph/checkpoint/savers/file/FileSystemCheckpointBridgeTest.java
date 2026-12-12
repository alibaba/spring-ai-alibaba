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
package com.alibaba.cloud.ai.graph.checkpoint.savers.file;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.PublishedCheckpointSaver;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@EnabledOnOs({ OS.LINUX, OS.MAC, OS.WINDOWS })
class FileSystemCheckpointBridgeTest {

	@TempDir
	Path directory;

	@Test
	void newDirectoryDefaultsToManaged() {
		var saver = saver();
		assertTrue(saver.managedCheckpointsEnabled());
		assertTrue(saver().managedCheckpointsEnabled());
		assertFalse(saver.checkpointBlobStore("fresh").collectGarbage(Duration.ZERO, 10).deletionEnabled());
	}

	@Test
	void defaultSaverRestoresParallelJournalAfterReopening() throws Exception {
		var run = thread(1);
		var dispatch = Map.of("step", 1);
		var saved = checkpoint("paused").withRuntimeData(Map.of("parallelDispatch", dispatch));
		saver().put(run, saved);

		var restored = saver().get(run).orElseThrow();
		assertEquals(saved.getId(), restored.getId());
		assertEquals("paused", restored.getState().get("progress"));
		assertEquals(dispatch, restored.runtimeData().get("parallelDispatch"));
	}

	@Test
	void publishedProcessesShareBareStateBeforeCutoverAndCannotChangeTheFrozenProgressAfterward() throws Exception {
		try (var published = new PublishedCheckpointSaver()) {
			var builder = published.builder("file.FileSystemSaver");
			published.configure(builder, "targetFolder", Path.class, directory);
			published.configure(builder, "maxCachedThreads", int.class, 0);
			var old = published.build(builder);
			var config = RunnableConfig.builder().threadId("bridge").build();
			published.write(old, "bridge", Map.of("progress", "old"));

			var bridge = saver();
			assertFalse(bridge.managedCheckpointsEnabled());
			assertEquals("old", bridge.get(config).orElseThrow().getState().get("progress"));
			bridge.put(config, checkpoint("bridge"));
			assertEquals("bridge", published.read(old, "bridge", "progress"));

			// A restarted binary can continue after rolling the application back.
			var rolledBack = published.build(builder);
			published.write(rolledBack, "bridge", Map.of("progress", "before cutover"));
			assertEquals("before cutover", published.read(rolledBack, "bridge", "progress"));

			bridge.activateManagedCheckpointWrites();
			published.write(rolledBack, "bridge", Map.of("progress", "late old write"));
			assertThrows(IllegalStateException.class, () -> bridge.put(config, checkpoint("stale bridge")));
			assertThrows(IllegalStateException.class, () -> bridge.get(config));

			var managed = saver();
			assertTrue(managed.managedCheckpointsEnabled());
			assertEquals("before cutover", managed.get(config).orElseThrow().getState().get("progress"));
			managed.put(config, checkpoint("managed"));
			assertEquals("managed", managed.get(config).orElseThrow().getState().get("progress"));
			assertEquals("late old write", published.read(rolledBack, "bridge", "progress"));
		}
	}

	@Test
	void failedBatchedCopyLeavesLegacyReadableAndCanBeRetried() throws Exception {
		assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
		var legacy = FileSystemSaver.builder().targetFolder(directory).managedCheckpoints(false).build();
		for (int i = 0; i < 66; i++) {
			legacy.put(thread(i), checkpoint("progress-" + i));
		}
		var large = new byte[9 * 1024 * 1024];
		large[large.length - 1] = 42;
		var largeThread = thread(66);
		legacy.put(largeThread, Checkpoint.builder().nodeId("prepare").nextNodeId("finish")
			.state(Map.of("large", large)).build());

		var bridge = saver();
		assertFalse(bridge.managedCheckpointsEnabled());
		Path inaccessible = directory.resolve("thread-cutover-65.saver");
		var permissions = Files.getPosixFilePermissions(inaccessible);
		try {
			Files.setPosixFilePermissions(inaccessible, PosixFilePermissions.fromString("---------"));
			assumeFalse(Files.isReadable(inaccessible));
			assertThrows(UncheckedIOException.class, bridge::activateManagedCheckpointWrites);
			var reopened = saver();
			assertFalse(reopened.managedCheckpointsEnabled());
			assertEquals("progress-0", reopened.get(thread(0)).orElseThrow().getState().get("progress"));
		}
		finally {
			Files.setPosixFilePermissions(inaccessible, permissions);
		}

		bridge.activateManagedCheckpointWrites();
		var managed = saver();
		assertTrue(managed.managedCheckpointsEnabled());
		for (int i = 0; i < 66; i++) {
			assertEquals("progress-" + i, managed.get(thread(i)).orElseThrow().getState().get("progress"));
		}
		assertArrayEquals(large, (byte[]) managed.get(largeThread).orElseThrow().getState().get("large"));
		assertThrows(IllegalStateException.class, () -> bridge.get(thread(0)));
	}

	private static RunnableConfig thread(int index) {
		return RunnableConfig.builder().threadId("cutover-" + index).build();
	}

	private FileSystemSaver saver() {
		return FileSystemSaver.builder().targetFolder(directory).build();
	}

	private static Checkpoint checkpoint(String value) {
		return Checkpoint.builder().nodeId("prepare").nextNodeId("finish").state(Map.of("progress", value)).build();
	}

}
