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
import com.alibaba.cloud.ai.graph.agent.flow.agent.SequentialAgent;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitExceededException;
import com.alibaba.cloud.ai.graph.agent.hook.modelcalllimit.ModelCallLimitHook;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;

import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ModelCallBudgetTest {

	private final AtomicInteger calls = new AtomicInteger();

	private final ChatModel model = prompt -> {
		calls.incrementAndGet();
		return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))));
	};

	@Test
	void onlyThreadBudgetSurvivesANewInvocation() throws Exception {
		var hook = ModelCallLimitHook.builder().threadLimit(2).runLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR).build();
		var agent = ReactAgent.builder().name("budget").model(model).hooks(List.of(hook))
			.saver(new MemorySaver()).build();

		assertEquals("ok", agent.call("one", config("a")).getText());
		assertEquals("ok", agent.call("two", config("a")).getText());
		var failure = assertThrows(ModelCallLimitExceededException.class, () -> agent.call("three", config("a")));
		assertEquals(2, failure.getThreadCount());
		assertEquals(0, failure.getRunCount());
		assertEquals("ok", agent.call("one", config("b")).getText());
		assertEquals(3, calls.get());
	}

	@Test
	void endReplacesThePreviousOutputWithoutCallingTheModel() throws Exception {
		var hook = ModelCallLimitHook.builder().threadLimit(1).build();
		var agent = ReactAgent.builder().name("answerer").model(model).outputKey("answer")
			.hooks(List.of(hook)).saver(new MemorySaver()).build();
		var run = config("a");

		assertEquals("ok", agent.call("one", run).getText());
		assertEquals("Model call limits exceeded: thread limit (1/1)", agent.call("two", run).getText());
		assertEquals(1, calls.get());
	}

	@Test
	void aMissingOrReusedExecutionIdCannotCarryTheRunBudgetIntoAnotherRun() {
		var hook = ModelCallLimitHook.builder().threadLimit(3).runLimit(1)
			.exitBehavior(ModelCallLimitHook.ExitBehavior.ERROR).build();
		for (boolean hasId : List.of(false, true)) {
			var data = new HashMap<String, Object>();
			if (hasId) {
				data.put(GraphLifecycleListener.EXECUTION_ID_KEY, "old");
			}
			var run = config("a");
			data.putAll(hook.afterModel(new OverAllState(data), run).join());
			var restored = new OverAllState(data);
			var failure = assertThrows(ModelCallLimitExceededException.class, () -> hook.beforeModel(restored, run));
			assertEquals(1, failure.getRunCount());
			assertEquals(1, failure.getThreadCount());
			assertEquals(0, hook.beforeModel(restored, config("a")).join().size());
		}
	}

	@Test
	void independentCallsWithoutASaverDoNotShareCounts() throws Exception {
		var hook = ModelCallLimitHook.builder().threadLimit(1).runLimit(1).build();
		var agent = ReactAgent.builder().name("stateless").model(model).hooks(List.of(hook)).build();
		var run = config("a");
		assertEquals("ok", agent.call("one", run).getText());
		assertEquals("ok", agent.call("two", run).getText());
		assertEquals(2, calls.get());
	}

	@Test
	void flowHooksUseTheirOwningAgentName() throws Exception {
		var hook = ModelCallLimitHook.builder().threadLimit(1).build();
		var child = ReactAgent.builder().name("child").model(model).build();
		var flow = SequentialAgent.builder().name("flow").subAgents(List.of(child)).hooks(List.of(hook)).build();
		flow.getGraph();
		assertEquals("flow", hook.getAgentName());
	}

	private static RunnableConfig config(String thread) {
		return RunnableConfig.builder().threadId(thread).addMetadata("_stream_", false).build();
	}

}
