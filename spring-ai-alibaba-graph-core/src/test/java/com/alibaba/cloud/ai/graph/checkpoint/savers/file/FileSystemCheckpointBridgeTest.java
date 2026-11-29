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

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledOnOs({ OS.LINUX, OS.MAC })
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

	private FileSystemSaver saver() {
		return FileSystemSaver.builder().targetFolder(directory).build();
	}

	private static Checkpoint checkpoint(String value) {
		return Checkpoint.builder().nodeId("prepare").nextNodeId("finish").state(Map.of("progress", value)).build();
	}

}
