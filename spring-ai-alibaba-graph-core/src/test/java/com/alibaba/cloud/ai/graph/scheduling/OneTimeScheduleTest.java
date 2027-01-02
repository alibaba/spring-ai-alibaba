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

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import org.springframework.beans.BeanUtils;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OneTimeScheduleTest {

	private final ScheduledAgentManagerFactory factory = mock(ScheduledAgentManagerFactory.class);

	private final ScheduledAgentManager manager = mock(ScheduledAgentManager.class);

	private final TaskScheduler scheduler = mock(TaskScheduler.class);

	private final CompiledGraph graph = mock(CompiledGraph.class);

	private MockedStatic<ScheduledAgentManagerFactory> factoryAccess;

	@BeforeEach
	void setUp() {
		factoryAccess = mockStatic(ScheduledAgentManagerFactory.class);
		factoryAccess.when(ScheduledAgentManagerFactory::getInstance).thenReturn(factory);
		when(factory.getManager()).thenReturn(manager);
		when(manager.getTaskScheduler()).thenReturn(scheduler);
		when(manager.registerTask(any())).thenReturn("task");
	}

	@AfterEach
	void tearDown() {
		factoryAccess.close();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void releasesOneTimeTaskAfterTheScheduledRun(boolean fail) {
		if (fail) {
			when(graph.invoke(any(OverAllState.class), any(RunnableConfig.class)))
				.thenThrow(new IllegalStateException("graph failed"));
		}
		var task = new ScheduledAgentTask(graph, ScheduleConfig.builder().initialDelay(0).build()).start();
		var callback = ArgumentCaptor.forClass(Runnable.class);
		verify(scheduler).schedule(callback.capture(), any(Instant.class));
		verify(manager, never()).unregisterTask("task");

		callback.getValue().run();

		verify(graph).invoke(any(OverAllState.class), any(RunnableConfig.class));
		verify(manager).unregisterTask("task");
		task.stop();
		verify(manager).unregisterTask("task");
	}

	@Test
	void shutdownAllowsCompletionToUnregisterBeforeTheSchedulerTerminates() throws Exception {
		var owner = BeanUtils.instantiateClass(DefaultScheduledAgentManager.class);
		var pool = (ThreadPoolTaskScheduler) owner.getTaskScheduler();
		var stopping = new CountDownLatch(1);
		var task = mock(ScheduledAgentTask.class);
		var id = owner.registerTask(task);
		doAnswer(invocation -> {
			stopping.countDown();
			return null;
		}).when(task).stop();

		// Complete only once shutdown holds the manager's write lock.
		var completion = pool.getScheduledThreadPoolExecutor().submit(() -> {
			stopping.await();
			return owner.unregisterTask(id);
		});
		try {
			assertTimeoutPreemptively(Duration.ofSeconds(5), owner::shutdown);
			completion.get(5, TimeUnit.SECONDS);
		}
		finally {
			stopping.countDown();
			owner.shutdown();
		}
	}

	@Test
	void recurringTaskStaysRegisteredWithItsOriginalManagerUntilStopped() {
		var config = ScheduleConfig.builder().initialDelay(0).fixedRate(1000).build();
		var task = new ScheduledAgentTask(graph, config).start();
		var callback = ArgumentCaptor.forClass(Runnable.class);
		verify(scheduler).scheduleAtFixedRate(callback.capture(), any(Instant.class), any(Duration.class));
		callback.getValue().run();
		verify(manager, never()).unregisterTask("task");

		var replacement = mock(ScheduledAgentManager.class);
		when(factory.getManager()).thenReturn(replacement);
		task.stop();
		verify(manager).unregisterTask("task");
		verify(replacement, never()).unregisterTask("task");
	}

}
