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

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.file.FileSystemSaver;
import com.alibaba.cloud.ai.graph.serializer.std.ObjectStreamStateSerializer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that a legacy checkpoint file never escapes the target folder, whatever the
 * thread id contains.
 */
public class FileSystemSaverThreadIdTraversalTest {

	@TempDir
	Path root;

	@ParameterizedTest
	@ValueSource(strings = { "../escaped", "x/../../escaped", "../../escaped", "..", ".", "a/b/c" })
	public void threadIdCannotEscapeTheTargetFolder(String threadId) throws Exception {
		FileSystemSaver saver = saver();
		RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();

		assertThrows(IllegalArgumentException.class, () -> saver.put(config, checkpoint()));

		assertNoFileOutsideTargetFolder();
	}

	@Test
	public void backslashInThreadIdIsRejectedOnEveryPlatform() throws Exception {
		FileSystemSaver saver = saver();
		RunnableConfig config = RunnableConfig.builder().threadId("a\\b").build();

		assertThrows(IllegalArgumentException.class, () -> saver.put(config, checkpoint()));

		assertNoFileOutsideTargetFolder();
	}

	@Test
	public void absoluteThreadIdIsRejected() throws Exception {
		FileSystemSaver saver = saver();
		RunnableConfig config = RunnableConfig.builder()
			.threadId(root.getParent().resolve("absolute-escape").toString())
			.build();

		assertThrows(IllegalArgumentException.class, () -> saver.put(config, checkpoint()));

		assertNoFileOutsideTargetFolder();
	}

	@Test
	public void safeThreadIdsKeepTheirOriginalFileName() throws Exception {
		FileSystemSaver saver = saver();
		RunnableConfig config = RunnableConfig.builder().threadId("thread-123").build();

		saver.put(config, checkpoint());

		assertTrue(Files.exists(root.resolve("thread-thread-123.saver")));
	}

	@Test
	public void regexLikeThreadIdsKeepTheirOriginalFileName() throws Exception {
		FileSystemSaver saver = saver();
		RunnableConfig config = RunnableConfig.builder().threadId("thread-[a](b)+").build();

		saver.put(config, checkpoint());

		assertTrue(Files.exists(root.resolve("thread-thread-[a](b)+.saver")));
	}

	@Test
	public void threadIdLookingLikeAnEncodedNameKeepsItsOriginalFileName() throws Exception {
		FileSystemSaver saver = saver();
		RunnableConfig config = RunnableConfig.builder().threadId("enc-abc").build();

		saver.put(config, checkpoint());

		assertTrue(Files.exists(root.resolve("thread-enc-abc.saver")));
	}

	@Test
	public void aRejectedThreadIdLeavesNoFileBehind() throws Exception {
		FileSystemSaver saver = saver();
		RunnableConfig config = RunnableConfig.builder().threadId("x/../../escaped").build();

		assertThrows(IllegalArgumentException.class, () -> saver.put(config, checkpoint()));

		try (Stream<Path> files = Files.list(root)) {
			assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".saver")),
					"a checkpoint file was created for a rejected thread id");
		}
	}

	@Test
	public void aThreadIdIsReadBackByTheSameThreadId() throws Exception {
		FileSystemSaver saver = saver();
		RunnableConfig config = RunnableConfig.builder().threadId("thread-123").build();

		saver.put(config, checkpoint());

		var loaded = saver.list(config);
		assertEquals(1, loaded.size());
		assertEquals(Map.of("value", "payload"), loaded.iterator().next().getState());
	}

	@Test
	public void releaseOfASafeThreadStaysInsideTheTargetFolder() throws Exception {
		FileSystemSaver saver = saver();
		RunnableConfig config = RunnableConfig.builder().threadId("thread-123").build();

		saver.put(config, checkpoint());
		saver.release(config);

		assertTrue(Files.exists(root.resolve("thread-thread-123-v1.saver")));
		assertNoFileOutsideTargetFolder();
	}

	private void assertNoFileOutsideTargetFolder() throws Exception {
		try (Stream<Path> files = Files.walk(root)) {
			assertTrue(files.allMatch(path -> path.normalize().startsWith(root.toAbsolutePath().normalize())),
					"a checkpoint file escaped the target folder");
		}
	}

	private FileSystemSaver saver() {
		return FileSystemSaver.builder()
			.managedCheckpoints(false)
			.targetFolder(root)
			.stateSerializer(new ObjectStreamStateSerializer(OverAllState::new))
			.build();
	}

	private static Checkpoint checkpoint() {
		return Checkpoint.builder().nodeId("node").nextNodeId("next").state(Map.of("value", "payload")).build();
	}

}
