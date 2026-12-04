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
package com.alibaba.cloud.ai.graph.checkpoint.savers;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VersionedMemorySaverTest {

	private final VersionedMemorySaver saver = VersionedMemorySaver.builder().build();

	private final RunnableConfig config = RunnableConfig.builder().threadId("workflow").build();

	@Test
	void listedVersionsDoNotChangeWhenAnotherVersionIsReleased() throws Exception {
		releaseVersion();
		var versions = saver.versionsByThreadId(config);

		releaseVersion();

		assertEquals(List.of(1), List.copyOf(versions));
		assertEquals(List.of(1, 2), List.copyOf(saver.versionsByThreadId(config)));
		assertEquals(Optional.of(2), saver.lastVersionByThreadId(config));
	}

	@Test
	void listedVersionsCannotRemoveSavedHistory() throws Exception {
		releaseVersion();
		var versions = saver.versionsByThreadId(config);

		assertThrows(UnsupportedOperationException.class, versions::clear);
		assertEquals(List.of(1), List.copyOf(saver.versionsByThreadId(config)));
		assertEquals(Optional.of(1), saver.lastVersionByThreadId(config));

		releaseVersion();
		assertEquals(Optional.of(2), saver.lastVersionByThreadId(config));
	}

	@Test
	void missingHistoryReturnsNoVersions() {
		assertEquals(List.of(), List.copyOf(saver.versionsByThreadId(config)));
		assertEquals(Optional.empty(), saver.lastVersionByThreadId(config));
	}

	private void releaseVersion() throws Exception {
		var checkpoint = Checkpoint.builder().nodeId("step").nextNodeId("end").state(Map.of()).build();
		saver.release(saver.put(config, checkpoint));
	}

}
