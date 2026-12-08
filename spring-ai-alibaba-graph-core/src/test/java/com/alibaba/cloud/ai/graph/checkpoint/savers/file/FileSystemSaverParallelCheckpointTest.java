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

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Regression coverage for a default filesystem saver failing on Windows before managed
 * storage accepted the platform default filesystem.
 * <p>
 * {@code "parallelDispatch"} is a parallel task-journal key that is not in the bare
 * checkpoint allow-list of {@code GraphRunnerContext.canWriteBareCheckpoint}, so the
 * legacy single-file layout cannot store such a checkpoint
 * ({@code Checkpoint.bareStateForStorage()} throws). On the managed store it round-trips.
 * </p>
 */
class FileSystemSaverParallelCheckpointTest {

	@TempDir
	Path directory;

	@Test
	void defaultFileSaverPersistsCheckpointsThatRequireVersionedLayout() throws Exception {
		var saver = FileSystemSaver.builder().targetFolder(directory).build();
		assertTrue(saver.managedCheckpointsEnabled(), "the default filesystem must use the managed store");
		var config = RunnableConfig.builder().threadId("parallel").build();
		var checkpoint = Checkpoint.builder()
			.nodeId("__PARALLEL__(__START__)")
			.nextNodeId("join")
			.state(Map.of("progress", "dispatched"))
			.build()
			.withRuntimeData(Map.of("parallelDispatch", Map.of("tasks", List.of("left", "right"))));
		saver.put(config, checkpoint);
		var restored = saver.get(config).orElseThrow();
		assertEquals("dispatched", restored.getState().get("progress"));
		assertEquals(Map.of("tasks", List.of("left", "right")),
				restored.runtimeData().get("parallelDispatch"));
	}

}
