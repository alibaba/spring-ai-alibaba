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

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.StateGraph;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A repeating schedule built without {@code initialDelay} starts right away.
 */
class ScheduleWithoutInitialDelayTest {

	@Test
	void fixedDelayWithoutInitialDelayRunsTheGraph() throws Exception {
		assertScheduleRuns(ScheduleConfig.builder().fixedDelay(50).build());
	}

	@Test
	void fixedRateWithoutInitialDelayRunsTheGraph() throws Exception {
		assertScheduleRuns(ScheduleConfig.builder().fixedRate(50).build());
	}

	@Test
	void initialDelayStillSelectsOneTimeMode() {
		assertEquals(ScheduleConfig.ScheduleMode.ONE_TIME,
				ScheduleConfig.builder().initialDelay(10).build().getMode());
		assertEquals(10L, ScheduleConfig.builder().fixedDelay(50).initialDelay(10).build().getInitialDelay());
	}

	private static void assertScheduleRuns(ScheduleConfig config) throws Exception {
		CountDownLatch runs = new CountDownLatch(2);
		CompiledGraph graph = new StateGraph().addNode("tick", node_async(state -> {
			runs.countDown();
			return Map.of();
		})).addEdge(START, "tick").addEdge("tick", END).compile();
		ScheduledAgentManager manager = ScheduledAgentManagerFactory.getInstance().getManager();
		int registeredBefore = manager.getActiveTaskCount();

		ScheduledAgentTask task = graph.schedule(config);
		try {
			assertTrue(runs.await(5, TimeUnit.SECONDS), "the scheduled graph should run repeatedly");
		}
		finally {
			task.stop();
		}
		assertEquals(registeredBefore, manager.getActiveTaskCount());
	}

}
