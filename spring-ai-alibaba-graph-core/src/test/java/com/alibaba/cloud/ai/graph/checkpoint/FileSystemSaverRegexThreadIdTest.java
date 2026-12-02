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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link FileSystemSaver#release(RunnableConfig)} with regex-like thread IDs.
 */
public class FileSystemSaverRegexThreadIdTest {

	@TempDir
	Path root;

	@Test
	public void releaseShouldNotThrowForUnbalancedRegexMetacharacters() throws Exception {
		FileSystemSaver saver = saver(root);

		for (String threadId : new String[] { "thread-[abc", "thread-a(b" }) {
			assertReleaseCycles(saver, root, threadId);
		}
	}

	@Test
	public void releaseShouldNotOverwriteEarlierVersionsForBalancedRegexThreadId() throws Exception {
		FileSystemSaver saver = saver(root);

		assertReleaseCycles(saver, root, "thread-[a](b)+", true);
	}

	private static void assertReleaseCycles(FileSystemSaver saver, Path root, String threadId) throws Exception {
		assertReleaseCycles(saver, root, threadId, false);
	}

	private static void assertReleaseCycles(FileSystemSaver saver, Path root, String threadId, boolean assertPriorVersion)
			throws Exception {
		RunnableConfig config = config(threadId);

		saver.put(config, checkpoint("first"));
		var firstTag = saver.release(config);

		assertEquals(threadId, firstTag.threadId());
		assertFalse(Files.exists(root.resolve("thread-" + threadId + ".saver")));
		assertTrue(Files.exists(root.resolve("thread-" + threadId + "-v1.saver")));

		saver.put(config, checkpoint("second"));
		var secondReleaseTag = saver.release(config);

		assertEquals(threadId, secondReleaseTag.threadId());
		assertFalse(Files.exists(root.resolve("thread-" + threadId + ".saver")));
		if (assertPriorVersion) {
			assertTrue(Files.exists(root.resolve("thread-" + threadId + "-v1.saver")));
		}
		assertTrue(Files.exists(root.resolve("thread-" + threadId + "-v2.saver")));
	}

	private static FileSystemSaver saver(Path root) {
		return FileSystemSaver.builder().managedCheckpoints(false)
			.targetFolder(root)
			.stateSerializer(new ObjectStreamStateSerializer(OverAllState::new))
			.build();
	}

	private static RunnableConfig config(String threadId) {
		return RunnableConfig.builder().threadId(threadId).build();
	}

	private static Checkpoint checkpoint(String value) {
		return Checkpoint.builder().nodeId("node").nextNodeId("next").state(Map.of("value", value)).build();
	}

}
