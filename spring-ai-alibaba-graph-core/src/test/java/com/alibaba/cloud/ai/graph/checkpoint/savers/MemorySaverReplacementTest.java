/*
 * Copyright 2025-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.checkpoint.savers;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import org.junit.jupiter.api.Test;

import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MemorySaverReplacementTest {

	private final MemorySaver saver = MemorySaver.builder().managedCheckpoints(false).build();

	private final RunnableConfig config = RunnableConfig.builder().threadId("thread").build();

	@Test
	void replacesFirstMatchInPlaceWithoutIndexedAccess() throws Exception {
		// Indexed access during a scan would make replacement quadratic on a linked list.
		saver._checkpointsByThread.put("thread", new LinkedList<>() {
			@Override
			public Checkpoint get(int index) {
				throw new AssertionError("Unexpected indexed lookup");
			}

			@Override
			public Checkpoint set(int index, Checkpoint value) {
				throw new AssertionError("Unexpected indexed replacement");
			}
		});
		var oldest = checkpoint("target");
		var latest = checkpoint("latest");
		saver.put(config, oldest);
		saver.put(config, checkpoint("target"));
		saver.put(config, latest);

		var replace = config.withCheckPointId("target");
		var replacement = checkpoint("replacement");
		assertSame(replace, saver.put(replace, replacement));
		assertEquals(List.of(latest, replacement, oldest), List.copyOf(saver.list(config)));
	}

	@Test
	void appliesRetentionAfterReplacingTheOldestCheckpoint() throws Exception {
		saver.put(config, checkpoint("oldest"));
		var latest = checkpoint("latest");
		saver.put(config, latest);
		var replace = RunnableConfig.builder(config).checkPointId("oldest")
				.addMetadata(BaseCheckpointSaver.CHECKPOINTS_NUM_RETAINED, 1).build();

		saver.put(replace, checkpoint("replacement"));

		assertEquals(List.of(latest), List.copyOf(saver.list(config)));
	}

	@Test
	void missingIdLeavesHistoryUnchanged() throws Exception {
		var original = checkpoint("original");
		saver.put(config, original);
		var missing = config.withCheckPointId("missing");

		var error = assertThrows(NoSuchElementException.class, () -> saver.put(missing, checkpoint("new")));

		assertEquals("Checkpoint with id missing not found!", error.getMessage());
		assertEquals(List.of(original), List.copyOf(saver.list(config)));
	}

	private static Checkpoint checkpoint(String id) {
		return Checkpoint.builder().id(id).state(Map.of()).nodeId("node").nextNodeId("next").build();
	}

}
