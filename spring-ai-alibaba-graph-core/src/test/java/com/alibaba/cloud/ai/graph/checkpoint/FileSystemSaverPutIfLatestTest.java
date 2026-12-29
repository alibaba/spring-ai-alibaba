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

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.file.FileSystemSaver;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests conditional checkpoint appends on {@link FileSystemSaver} for stale-writer
 * protection across saver instances (see #4792). The control case keeps the original
 * unconditional {@code put} behaviour covered.
 */
class FileSystemSaverPutIfLatestTest {

	@TempDir
	Path directory;

	private FileSystemSaver newSaver(boolean managed) {
		return FileSystemSaver.builder()
			.targetFolder(directory)
			.managedCheckpoints(managed)
			.maxCachedThreads(0)
			.build();
	}

	private Checkpoint checkpoint(String label) {
		return Checkpoint.builder().nodeId("node").nextNodeId("next").state(Map.of("label", label)).build();
	}

	private List<String> labels(FileSystemSaver saver, RunnableConfig config) {
		return saver.list(config).stream().map(cp -> (String) cp.getState().get("label")).toList();
	}

	@Test
	void plainPutStillAllowsStaleAppend() throws Exception {
		// Control case: reproduces the original issue - unconditional put does not guard.
		FileSystemSaver a = newSaver(true);
		FileSystemSaver b = newSaver(true);
		RunnableConfig config = RunnableConfig.builder().threadId("control-thread").build();

		a.put(config, checkpoint("initial"));
		a.put(config, checkpoint("first-turn"));
		b.put(config, checkpoint("second-turn"));

		assertEquals(List.of("second-turn", "first-turn", "initial"), labels(a, config));
	}

	@Test
	void putIfLatestRejectsStaleAppendManaged() throws Exception {
		FileSystemSaver a = newSaver(true);
		FileSystemSaver b = newSaver(true);
		RunnableConfig config = RunnableConfig.builder().threadId("shared-managed").build();

		Checkpoint initial = checkpoint("initial");
		a.put(config, initial);
		String base = a.get(config).orElseThrow().getId();
		assertEquals(base, b.get(config).orElseThrow().getId());

		a.putIfLatest(config, base, checkpoint("first-turn"));
		assertThrows(IllegalStateException.class,
				() -> b.putIfLatest(config, base, checkpoint("second-turn")));

		assertEquals(List.of("first-turn", "initial"), labels(a, config));
	}

	@Test
	void putIfLatestRejectsStaleAppendLegacy() throws Exception {
		FileSystemSaver a = newSaver(false);
		FileSystemSaver b = newSaver(false);
		RunnableConfig config = RunnableConfig.builder().threadId("shared-legacy").build();

		Checkpoint initial = checkpoint("initial");
		a.put(config, initial);
		String base = a.get(config).orElseThrow().getId();
		assertEquals(base, b.get(config).orElseThrow().getId());

		a.putIfLatest(config, base, checkpoint("first-turn"));
		assertThrows(IllegalStateException.class,
				() -> b.putIfLatest(config, base, checkpoint("second-turn")));

		assertEquals(List.of("first-turn", "initial"), labels(a, config));
	}

	@Test
	void putIfLatestAcceptsMatchingBase() throws Exception {
		FileSystemSaver saver = newSaver(true);
		RunnableConfig config = RunnableConfig.builder().threadId("happy-path").build();

		Checkpoint initial = checkpoint("initial");
		saver.put(config, initial);
		String base = saver.get(config).orElseThrow().getId();

		saver.putIfLatest(config, base, checkpoint("next-turn"));

		assertEquals(List.of("next-turn", "initial"), labels(saver, config));
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestAppendsWithSelectedConfig(boolean managed) throws Exception {
		FileSystemSaver saver = newSaver(managed);
		RunnableConfig config = RunnableConfig.builder().threadId("selected-config-" + managed).build();

		Checkpoint initial = checkpoint("A");
		RunnableConfig selected = saver.put(config, initial);
		saver.putIfLatest(selected, initial.getId(), checkpoint("C"));

		assertEquals(List.of("C", "A"), labels(saver, config));
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestRejectsStaleSelectedConfig(boolean managed) throws Exception {
		FileSystemSaver a = newSaver(managed);
		FileSystemSaver b = newSaver(managed);
		RunnableConfig config = RunnableConfig.builder().threadId("stale-selected-" + managed).build();

		Checkpoint initial = checkpoint("A");
		RunnableConfig selected = a.put(config, initial);
		b.put(config, checkpoint("B"));

		assertThrows(IllegalStateException.class, () -> a.putIfLatest(selected, initial.getId(), checkpoint("C")));
		assertEquals("A", a.get(selected).orElseThrow().getState().get("label"));
		assertEquals(List.of("B", "A"), labels(a, config));
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestNullExpectedInitializesOnlyOnce(boolean managed) throws Exception {
		FileSystemSaver a = newSaver(managed);
		FileSystemSaver b = newSaver(managed);
		RunnableConfig config = RunnableConfig.builder().threadId("empty-initializer-" + managed).build();

		a.putIfLatest(config, null, checkpoint("A"));

		assertThrows(IllegalStateException.class, () -> b.putIfLatest(config, null, checkpoint("B")));
		assertEquals(List.of("A"), labels(a, config));
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestRejectsNonNullExpectedOnEmptyThread(boolean managed) throws Exception {
		FileSystemSaver saver = newSaver(managed);
		RunnableConfig config = RunnableConfig.builder().threadId("empty-nonnull-expected-" + managed).build();

		assertThrows(IllegalStateException.class,
				() -> saver.putIfLatest(config, "missing", checkpoint("A")));
		assertEquals(List.of(), labels(saver, config));
	}

	@ParameterizedTest
	@ValueSource(booleans = { true, false })
	void putIfLatestAppendsWhenSelectorIsOlderThanExpected(boolean managed) throws Exception {
		FileSystemSaver saver = newSaver(managed);
		RunnableConfig config = RunnableConfig.builder().threadId("older-selector-" + managed).build();

		RunnableConfig selectedA = saver.put(config, checkpoint("A"));
		Checkpoint latestB = checkpoint("B");
		saver.put(config, latestB);
		saver.putIfLatest(selectedA, latestB.getId(), checkpoint("C"));

		assertEquals(List.of("C", "B", "A"), labels(saver, config));
	}

}
