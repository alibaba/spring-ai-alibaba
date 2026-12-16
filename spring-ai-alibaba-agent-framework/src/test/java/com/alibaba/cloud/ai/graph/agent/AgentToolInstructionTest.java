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
package com.alibaba.cloud.ai.graph.agent;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.serializer.AgentInstructionMessage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("AgentTool instruction injection tests")
class AgentToolInstructionTest {

	@Test
	void subAgentReceivesTheInstructionOnceAndRendered() {
		var model = new CapturingChatModel("done");
		var child = ReactAgent.builder().name("child_agent").model(model).instruction("You are the child agent.")
				.saver(new MemorySaver()).build();
		var parent = RunnableConfig.builder().threadId("parent").build();

		new AgentTool.AgentToolExecutor(child).executeAgent("{\"input\":\"hello\"}",
				new ToolContext(Map.of(ToolContextConstants.AGENT_CONFIG_CONTEXT_KEY, parent)));

		List<Message> sent = Objects.requireNonNull(model.capturedInstructions(), "the model was never called");
		List<AgentInstructionMessage> instructions = sent.stream()
			.filter(AgentInstructionMessage.class::isInstance)
			.map(AgentInstructionMessage.class::cast)
			.toList();

		assertEquals(1, instructions.size(), "the sub-agent must receive its instruction exactly once, sent=" + sent);
		assertTrue(instructions.get(0).isRendered(),
				"the instruction that reaches the model must be rendered, sent=" + sent);
	}

	private static class CapturingChatModel implements ChatModel {

		private final String responseText;

		private final AtomicReference<List<Message>> instructions = new AtomicReference<>();

		private CapturingChatModel(String responseText) {
			this.responseText = responseText;
		}

		List<Message> capturedInstructions() {
			return this.instructions.get();
		}

		@Override
		public ChatResponse call(Prompt prompt) {
			this.instructions.set(List.copyOf(prompt.getInstructions()));
			return new ChatResponse(List.of(new Generation(new AssistantMessage(this.responseText))));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(call(prompt));
		}

		@Override
		public ToolCallingChatOptions getOptions() {
			return ToolCallingChatOptions.builder().build();
		}
	}

}
