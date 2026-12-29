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

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class FileSystemSaverInitializationTest {

	@TempDir
	Path directory;

	@Test
	void failedParentDirectorySyncDoesNotBlockLegacyReadOrRetry() throws Exception {
		assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
		var saver = openLegacy();
		var run = RunnableConfig.builder().threadId("legacy").build();
		var checkpoint = Checkpoint.builder().nodeId("node").nextNodeId("next").state(Map.of("value", "saved")).build();
		saver.put(run, checkpoint);

		var permissions = Files.getPosixFilePermissions(directory);
		try {
			// Allow creating files by name but reject opening the directory for sync.
			Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("-wx------"));
			assumeFalse(Files.isReadable(directory));
			assertThrows(UncheckedIOException.class, saver::activateManagedCheckpointWrites);
			assertEquals(checkpoint.getId(), saver.get(run).orElseThrow().getId());
			assertEquals(checkpoint.getId(), openLegacy().get(run).orElseThrow().getId());
			assertFalse(Files.exists(directory.resolve(".managed-checkpoints")));
		}
		finally {
			Files.setPosixFilePermissions(directory, permissions);
		}

		saver.activateManagedCheckpointWrites();
		var reopened = openLegacy();
		assertTrue(reopened.managedCheckpointsEnabled());
		assertEquals(checkpoint.getId(), reopened.get(run).orElseThrow().getId());
		assertThrows(IllegalStateException.class, () -> saver.get(run));
	}

	private FileSystemSaver openLegacy() {
		return FileSystemSaver.builder().targetFolder(directory).managedCheckpoints(false).maxCachedThreads(0).build();
	}

}
