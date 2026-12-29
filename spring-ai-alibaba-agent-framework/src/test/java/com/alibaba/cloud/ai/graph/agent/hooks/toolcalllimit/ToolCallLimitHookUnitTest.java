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
package com.alibaba.cloud.ai.graph.agent.hooks.toolcalllimit;

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import com.alibaba.cloud.ai.graph.agent.hook.toolcalllimit.ToolCallLimitExceededException;
import com.alibaba.cloud.ai.graph.agent.hook.toolcalllimit.ToolCallLimitHook;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolCallLimitHookUnitTest {

	@Test
	void beforeModelAllowsFinalAnswerWhenRunLimitReachedWithErrorBehavior() {
		ToolCallLimitHook hook = ToolCallLimitHook.builder()
			.runLimit(1)
			.exitBehavior(ToolCallLimitHook.ExitBehavior.ERROR)
			.build();
		hook.setAgentName("test-agent");

		RunnableConfig config = RunnableConfig.builder().threadId("t1").build();
		AssistantMessage firstCall = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("id-1", "function", "weather", "{}")))
			.build();
		OverAllState stateAfterFirstCall = new OverAllState(Map.of(
				GraphLifecycleListener.EXECUTION_ID_KEY, "exec-1",
				"messages", List.of(firstCall)));

		// First tool call is within runLimit(1) and updates run count to 1
		Map<String, Object> updates = hook.afterModel(stateAfterFirstCall, config).join();
		assertFalse(updates.isEmpty());

		// Next turn beforeModel should allow the model to run and synthesize the final answer
		Map<String, Object> nextState = new HashMap<>(updates);
		nextState.put(GraphLifecycleListener.EXECUTION_ID_KEY, "exec-1");
		Map<String, Object> beforeUpdates = hook.beforeModel(new OverAllState(nextState), config).join();
		assertTrue(beforeUpdates.isEmpty());

		// If the model attempts a second tool call, afterModel must reject it
		AssistantMessage secondCall = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("id-2", "function", "weather", "{}")))
			.build();
		nextState.put("messages", List.of(secondCall));

		assertThrows(ToolCallLimitExceededException.class,
				() -> hook.afterModel(new OverAllState(nextState), config).join());
	}

	@Test
	void beforeModelDoesNotJumpToEndWhenRunLimitReachedWithEndBehavior() {
		ToolCallLimitHook hook = ToolCallLimitHook.builder()
			.runLimit(1)
			.exitBehavior(ToolCallLimitHook.ExitBehavior.END)
			.build();
		hook.setAgentName("test-agent");

		RunnableConfig config = RunnableConfig.builder().threadId("t2").build();
		AssistantMessage firstCall = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("id-1", "function", "weather", "{}")))
			.build();
		OverAllState stateAfterFirstCall = new OverAllState(Map.of(
				GraphLifecycleListener.EXECUTION_ID_KEY, "exec-2",
				"messages", List.of(firstCall)));

		Map<String, Object> updates = hook.afterModel(stateAfterFirstCall, config).join();
		assertFalse(updates.isEmpty());

		Map<String, Object> nextState = new HashMap<>(updates);
		nextState.put(GraphLifecycleListener.EXECUTION_ID_KEY, "exec-2");
		Map<String, Object> beforeUpdates = hook.beforeModel(new OverAllState(nextState), config).join();
		assertTrue(beforeUpdates.isEmpty());

		// Attempting a second tool call triggers END jump in afterModel
		AssistantMessage secondCall = AssistantMessage.builder()
			.content("")
			.toolCalls(List.of(new AssistantMessage.ToolCall("id-2", "function", "weather", "{}")))
			.build();
		nextState.put("messages", List.of(secondCall));

		Map<String, Object> afterUpdates = hook.afterModel(new OverAllState(nextState), config).join();
		assertEquals(JumpTo.end, afterUpdates.get("jump_to"));
	}

}
