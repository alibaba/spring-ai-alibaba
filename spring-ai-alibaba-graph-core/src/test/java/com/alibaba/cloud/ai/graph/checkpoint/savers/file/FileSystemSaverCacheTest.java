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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class FileSystemSaverCacheTest {

	@TempDir
	Path tempDir;

	private static RunnableConfig config(String threadId) {
		return RunnableConfig.builder().threadId(threadId).build();
	}

	private static Checkpoint checkpoint(String value) {
		return Checkpoint.builder()
				.nodeId("node")
				.nextNodeId("next")
				.state(Map.of("value", value))
				.build();
	}

	@Test
	public void shouldLoadLatestCheckpointWhenCacheDisabled() throws Exception {
		FileSystemSaver saver = FileSystemSaver.builder().managedCheckpoints(false)
				.targetFolder(tempDir)
				.maxCachedThreads(0)
				.build();
		RunnableConfig config = config("thread-1");
		Checkpoint checkpoint = checkpoint("v1");

		RunnableConfig checkpointConfig = saver.put(config, checkpoint);

		assertEquals(checkpoint.getId(), saver.get(config).orElseThrow().getId());
		assertEquals(checkpoint.getId(), saver.get(checkpointConfig).orElseThrow().getId());
		assertEquals(1, saver.list(config).size());
	}

	@Test
	public void shouldLoadEvictedLatestCheckpointFromFile() throws Exception {
		FileSystemSaver saver = FileSystemSaver.builder().managedCheckpoints(false)
				.targetFolder(tempDir)
				.maxCachedThreads(1)
				.build();
		RunnableConfig firstThread = config("thread-1");
		RunnableConfig secondThread = config("thread-2");
		Checkpoint firstCheckpoint = checkpoint("v1");
		Checkpoint secondCheckpoint = checkpoint("v2");

		saver.put(firstThread, firstCheckpoint);
		saver.put(secondThread, secondCheckpoint);

		assertEquals(firstCheckpoint.getId(), saver.get(firstThread).orElseThrow().getId());
		assertEquals(secondCheckpoint.getId(), saver.get(secondThread).orElseThrow().getId());
	}

	@Test
	public void releaseShouldReturnHistoryAndClearLatestCache() throws Exception {
		FileSystemSaver saver = FileSystemSaver.builder().managedCheckpoints(false)
				.targetFolder(tempDir)
				.build();
		RunnableConfig config = config("thread-1");
		Checkpoint firstCheckpoint = checkpoint("v1");
		Checkpoint secondCheckpoint = checkpoint("v2");

		saver.put(config, firstCheckpoint);
		saver.put(config, secondCheckpoint);

		assertEquals(secondCheckpoint.getId(), saver.get(config).orElseThrow().getId());

		var tag = saver.release(config);

		assertEquals("thread-1", tag.threadId());
		assertEquals(2, tag.checkpoints().size());
		assertTrue(saver.get(config).isEmpty());
		assertFalse(Files.exists(tempDir.resolve("thread-thread-1.saver")));
		assertTrue(Files.exists(tempDir.resolve("thread-thread-1-v1.saver")));
	}

	@Test
	public void emptyHistoryShouldClearCachedLatestAfterExternalRelease() throws Exception {
		var writer = FileSystemSaver.builder().managedCheckpoints(false).targetFolder(tempDir).build();
		var reader = FileSystemSaver.builder().managedCheckpoints(false).targetFolder(tempDir).build();
		var config = config("shared-thread");
		var original = checkpoint("original");

		writer.put(config, original);
		assertEquals(original.getId(), reader.get(config).orElseThrow().getId());

		writer.release(config);
		assertTrue(reader.list(config).isEmpty());
		assertTrue(reader.get(config).isEmpty());

		var replacement = checkpoint("replacement");
		writer.put(config, replacement);
		assertEquals(replacement.getId(), reader.list(config).iterator().next().getId());
		assertEquals(replacement.getId(), reader.get(config).orElseThrow().getId());
	}

	@Test
	public void shouldRetainOnlyLatestCheckpoints() throws Exception {
		FileSystemSaver saver = FileSystemSaver.builder().managedCheckpoints(false)
				.targetFolder(tempDir)
				.build();
		RunnableConfig config = RunnableConfig.builder()
				.threadId("thread-retained")
				.checkpointsNumRetained(2)
				.build();

		Checkpoint firstCheckpoint = checkpoint("v1");
		Checkpoint secondCheckpoint = checkpoint("v2");
		Checkpoint thirdCheckpoint = checkpoint("v3");

		saver.put(config, firstCheckpoint);
		saver.put(config, secondCheckpoint);
		saver.put(config, thirdCheckpoint);

		var checkpoints = java.util.List.copyOf(saver.list(config));
		assertEquals(2, checkpoints.size());
		assertEquals(thirdCheckpoint.getId(), checkpoints.get(0).getId());
		assertEquals(secondCheckpoint.getId(), checkpoints.get(1).getId());
		assertTrue(saver.get(config).orElseThrow().getId().equals(thirdCheckpoint.getId()));
		assertTrue(saver.get(RunnableConfig.builder(config).checkPointId(firstCheckpoint.getId()).build()).isEmpty());
	}

	@Test
	public void deleteFileShouldClearLatestCache() throws Exception {
		FileSystemSaver saver = FileSystemSaver.builder().managedCheckpoints(false)
				.targetFolder(tempDir)
				.build();
		RunnableConfig config = config("thread-1");
		Checkpoint checkpoint = checkpoint("v1");

		saver.put(config, checkpoint);
		assertEquals(checkpoint.getId(), saver.get(config).orElseThrow().getId());

		assertTrue(saver.deleteFile(config));
		assertTrue(saver.get(config).isEmpty());
	}

}
