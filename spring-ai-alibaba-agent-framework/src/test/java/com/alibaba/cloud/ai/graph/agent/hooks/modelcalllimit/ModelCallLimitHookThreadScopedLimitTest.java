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

import com.alibaba.cloud.ai.graph.GraphLifecycleListener;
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

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelCallLimitHookThreadScopedLimitTest {

	@Test
	void threadLimitAccumulatesAcrossInvocations() throws Exception {
		ModelCallLimitHook hook = ModelCallLimitHook.builder()
			.threadLimit(2)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR)
			.build();
		ReactAgent agent = agent(hook);
		RunnableConfig config = config("model-limit-thread-scope");

		assertTrue(agent.invoke("first", config).isPresent());
		assertTrue(agent.invoke("second", config).isPresent());

		assertThrows(ModelCallLimitExceededException.class, () -> agent.invoke("third", config));
	}

	@Test
	void runLimitDoesNotAccumulateAcrossInvocations() throws Exception {
		ModelCallLimitHook hook = ModelCallLimitHook.builder()
			.runLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR)
			.build();
		ReactAgent agent = agent(hook);
		RunnableConfig config = config("model-run-limit-reset");

		assertTrue(agent.invoke("first", config).isPresent());
		assertTrue(agent.invoke("second", config).isPresent());
		assertTrue(agent.invoke("third", config).isPresent());
	}

	@Test
	void runLimitTripsWithinOneExecutionButResetsOnNewExecution() {
		ModelCallLimitHook hook = ModelCallLimitHook.builder()
			.runLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR)
			.build();
		RunnableConfig config = config("model-run-limit-within-execution");

		// one model call has already happened in execution "exec-1"
		OverAllState state = new OverAllState(new HashMap<>(Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "exec-1")));
		Map<String, Object> afterFirstCall = hook.afterModel(state, config).join();

		// the next model call in the same execution must be blocked: runLimit(1) is exhausted
		OverAllState sameExecution = new OverAllState(new HashMap<>(Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "exec-1")));
		sameExecution.updateState(afterFirstCall);
		assertThrows(ModelCallLimitExceededException.class, () -> hook.beforeModel(sameExecution, config));

		// a new execution gets a fresh run budget, so the same stored state must not block
		OverAllState newExecution = new OverAllState(new HashMap<>(Map.of(GraphLifecycleListener.EXECUTION_ID_KEY, "exec-2")));
		newExecution.updateState(afterFirstCall);
		assertDoesNotThrow(() -> hook.beforeModel(newExecution, config));
	}

	@Test
	void endBehaviorExposesLimitMessageWhenAgentHasOutputKey() throws Exception {
		ModelCallLimitHook hook = ModelCallLimitHook.builder()
			.threadLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.END)
			.build();
		ReactAgent agent = ReactAgent.builder()
			.name("model-call-limit-output-key")
			.model(fixedModel())
			.hooks(List.of(hook))
			.saver(new MemorySaver())
			.outputKey("answer")
			.build();
		RunnableConfig config = config("model-limit-output-key");

		assertEquals("done", agent.call("first", config).getText());

		// the restored output key still holds "done"; the limit message must replace it
		String limited = agent.call("second", config).getText();
		assertTrue(limited.contains("Model call limits exceeded"), limited);
	}

	private static ReactAgent agent(ModelCallLimitHook hook) {
		return ReactAgent.builder()
			.name("model-call-limit-thread-scope")
			.model(fixedModel())
			.hooks(List.of(hook))
			.saver(new MemorySaver())
			.build();
	}

	private static ChatModel fixedModel() {
		return prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("done"))));
	}

	private static RunnableConfig config(String threadId) {
		return RunnableConfig.builder().threadId(threadId).build();
	}

}
