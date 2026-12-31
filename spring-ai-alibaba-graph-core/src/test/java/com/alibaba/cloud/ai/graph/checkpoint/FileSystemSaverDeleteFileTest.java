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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link FileSystemSaver#deleteFile(RunnableConfig)}.
 */
public class FileSystemSaverDeleteFileTest {

	@Test
	public void deleteFileShouldRemoveExistingCheckpoint() throws Exception {
		Path root = Files.createTempDirectory("checkpoint");
		FileSystemSaver saver = FileSystemSaver.builder().managedCheckpoints(false)
				.targetFolder(root)
				.stateSerializer(new ObjectStreamStateSerializer(OverAllState::new))
				.build();
		RunnableConfig config = RunnableConfig.builder().threadId("t1").build();

		Path checkpointFile = root.resolve("thread-t1.saver");
		Files.createFile(checkpointFile);

		assertTrue(Files.exists(checkpointFile));
		assertTrue(saver.deleteFile(config));
		assertFalse(Files.exists(checkpointFile));
		assertFalse(saver.deleteFile(config));
	}

	@Test
	public void deleteFileShouldBeThreadSafeWithConcurrentPutAndGet(@TempDir Path root) throws Exception {
		FileSystemSaver saver = FileSystemSaver.builder()
				.managedCheckpoints(false)
				.targetFolder(root)
				.stateSerializer(new ObjectStreamStateSerializer(OverAllState::new))
				.maxCachedThreads(16)
				.build();

		int workerCount = 6;
		int iterations = 80;
		ExecutorService executor = Executors.newFixedThreadPool(workerCount);
		CountDownLatch startLatch = new CountDownLatch(1);
		List<Future<?>> futures = new ArrayList<>();

		try {
			for (int w = 0; w < workerCount; w++) {
				final int workerId = w;
				futures.add(executor.submit(() -> {
					startLatch.await();
					for (int i = 0; i < iterations; i++) {
						String threadId = "thread-" + ((workerId + i) % 8);
						RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
						if (workerId % 2 == 0) {
							Checkpoint cp = Checkpoint.builder()
									.nodeId("node-" + i)
									.nextNodeId("next-" + i)
									.state(Map.of("k", i))
									.build();
							saver.put(config, cp);
							saver.get(config);
						}
						else {
							saver.deleteFile(config);
						}
					}
					return null;
				}));
			}

			startLatch.countDown();
			for (Future<?> future : futures) {
				future.get(30, TimeUnit.SECONDS);
			}
		}
		finally {
			executor.shutdownNow();
		}

		// After all concurrent operations finish, deleting every thread should leave no stale cached checkpoint.
		for (int t = 0; t < 8; t++) {
			RunnableConfig config = RunnableConfig.builder().threadId("thread-" + t).build();
			saver.deleteFile(config);
			assertTrue(saver.get(config).isEmpty(), "Expected no stale cached checkpoint for thread-" + t);
		}
	}

}
