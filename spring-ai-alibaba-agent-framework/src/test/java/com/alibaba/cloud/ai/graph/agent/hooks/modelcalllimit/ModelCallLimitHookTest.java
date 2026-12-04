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
package com.alibaba.cloud.ai.graph.agent.hooks.modelcalllimit;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitExceededException;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitHook;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link ModelCallLimitHook} that do not require a live model.
 *
 * The thread-level counter must survive across invocations sharing a thread id, while the
 * run-level counter must restart on every invocation.
 */
class ModelCallLimitHookTest {

	private static final String THREAD_ID = "model-call-limit";

	/**
	 * Answers directly, so a single invocation performs exactly one model call.
	 */
	private static ChatModel oneModelCall() {
		return prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
	}

	private static ReactAgent agent(ModelCallLimitHook hook, ChatModel model) throws Exception {
		return ReactAgent.builder()
				.name(THREAD_ID)
				.model(model)
				.hooks(List.of(hook))
				.saver(new MemorySaver())
				.build();
	}

	private static RunnableConfig newTurn() {
		return RunnableConfig.builder().threadId(THREAD_ID).addMetadata("_stream_", false).build();
	}

	@Test
	void threadLimitAccumulatesAcrossTurnsOnTheSameThread() throws Exception {
		ModelCallLimitHook hook = ModelCallLimitHook.builder()
				.threadLimit(2)
				.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR)
				.build();
		ReactAgent agent = agent(hook, oneModelCall());

		assertDoesNotThrow(() -> agent.call("first turn", newTurn()));
		assertDoesNotThrow(() -> agent.call("second turn", newTurn()));

		ModelCallLimitExceededException error = assertThrows(ModelCallLimitExceededException.class,
				() -> agent.call("third turn", newTurn()));
		assertEquals(2, error.getThreadCount());
		assertEquals(2, error.getThreadLimit());
	}

	@Test
	void runLimitRestartsOnEveryInvocation() throws Exception {
		ModelCallLimitHook hook = ModelCallLimitHook.builder()
				.runLimit(1)
				.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR)
				.build();
		ReactAgent agent = agent(hook, oneModelCall());

		assertDoesNotThrow(() -> agent.call("first turn", newTurn()));
		assertDoesNotThrow(() -> agent.call("second turn", newTurn()));
		assertDoesNotThrow(() -> agent.call("third turn", newTurn()));
	}

	@Test
	void threadLimitAndRunLimitAreCountedIndependently() throws Exception {
		ModelCallLimitHook hook = ModelCallLimitHook.builder()
				.threadLimit(3)
				.runLimit(1)
				.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR)
				.build();
		ReactAgent agent = agent(hook, oneModelCall());

		// Each turn performs exactly one model call, so the run budget is never exceeded
		// within a single turn and only the thread budget can stop the agent.
		assertDoesNotThrow(() -> agent.call("first turn", newTurn()));
		assertDoesNotThrow(() -> agent.call("second turn", newTurn()));
		assertDoesNotThrow(() -> agent.call("third turn", newTurn()));

		ModelCallLimitExceededException error = assertThrows(ModelCallLimitExceededException.class,
				() -> agent.call("fourth turn", newTurn()));
		assertEquals(3, error.getThreadCount());
		assertEquals(0, error.getRunCount());
		assertEquals(3, error.getThreadLimit());
		assertEquals(1, error.getRunLimit());
	}

	@Test
	void endBehaviorPublishesTheLimitMessageOnTheOutputKey() throws Exception {
		ModelCallLimitHook hook = ModelCallLimitHook.builder()
				.threadLimit(1)
				.exitBehavior(ModelCallLimitHook.ExitBehavior.END)
				.build();
		ReactAgent agent = ReactAgent.builder()
				.name(THREAD_ID)
				.model(oneModelCall())
				.hooks(List.of(hook))
				.saver(new MemorySaver())
				.outputKey("answer")
				.build();

		assertDoesNotThrow(() -> agent.call("first turn", newTurn()));

		var output = agent.invokeAndGetOutput("second turn", newTurn()).orElseThrow();
		Object answer = output.state().value("answer").orElse(null);

		assertNotNull(answer, "the limit message must be published under the agent output key");
		assertTrue(answer instanceof AssistantMessage,
				"the output key must carry an assistant message, but was: " + answer);
		assertTrue(((AssistantMessage) answer).getText().contains("Model call limits exceeded"),
				"the output key must carry the limit message, but was: " + answer);
	}

	@Test
	void runBudgetRestartsWhenTheStateCarriesNoExecutionId() {
		ModelCallLimitHook hook = ModelCallLimitHook.builder()
				.runLimit(1)
				.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR)
				.build();
		RunnableConfig firstRun = RunnableConfig.builder().build();
		RunnableConfig secondRun = RunnableConfig.builder().build();

		// CompiledGraph#invoke(OverAllState, config) does not install an execution id.
		OverAllState state = new OverAllState(hook.afterModel(new OverAllState(), firstRun).join());

		// Within one invocation the second model call exceeds the budget.
		assertThrows(ModelCallLimitExceededException.class, () -> hook.beforeModel(state, firstRun));

		// A new invocation must start its own budget instead of sharing the empty id.
		assertDoesNotThrow(() -> hook.beforeModel(state, secondRun));
	}

}
