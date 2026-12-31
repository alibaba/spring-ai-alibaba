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
package com.alibaba.cloud.ai.graph.scheduling;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DefaultScheduledAgentManagerTest {

	@Test
	void rejectsRegistrationThatRacesWithShutdown() throws Exception {
		var manager = newManager();
		var task = mock(ScheduledAgentTask.class);
		var getNameEntered = new CountDownLatch(1);
		var releaseGetName = new CountDownLatch(1);
		when(task.getName()).thenAnswer(invocation -> {
			getNameEntered.countDown();
			assertTrue(releaseGetName.await(5, TimeUnit.SECONDS));
			return "test";
		});
		var executor = Executors.newSingleThreadExecutor();
		try {
			var registration = executor.submit(() -> manager.registerTask(task));
			assertTrue(getNameEntered.await(5, TimeUnit.SECONDS));
			manager.shutdown();
			releaseGetName.countDown();

			var failure = assertThrows(ExecutionException.class, () -> registration.get(5, TimeUnit.SECONDS));
			assertInstanceOf(IllegalStateException.class, failure.getCause());
			assertTrue(manager.isShutdown());
			assertEquals(0, manager.getActiveTaskCount());
		}
		finally {
			releaseGetName.countDown();
			executor.shutdownNow();
			manager.shutdown();
		}
	}

	@Test
	void acceptsRegistrationsBeforeShutdownAndRejectsThemAfterward() throws Exception {
		var manager = newManager();
		var task = mock(ScheduledAgentTask.class);
		when(task.getName()).thenReturn("test");
		try {
			var taskId = manager.registerTask(task);
			assertEquals(task, manager.getTask(taskId).orElseThrow());
			assertTrue(manager.unregisterTask(taskId));

			manager.shutdown();
			assertThrows(IllegalStateException.class, () -> manager.registerTask(task));
			assertEquals(0, manager.getActiveTaskCount());
		}
		finally {
			manager.shutdown();
		}
	}

	private DefaultScheduledAgentManager newManager() throws ReflectiveOperationException {
		// Use an isolated instance so the test never shuts down the shared singleton.
		var constructor = DefaultScheduledAgentManager.class.getDeclaredConstructor();
		constructor.setAccessible(true);
		return constructor.newInstance();
	}

}
