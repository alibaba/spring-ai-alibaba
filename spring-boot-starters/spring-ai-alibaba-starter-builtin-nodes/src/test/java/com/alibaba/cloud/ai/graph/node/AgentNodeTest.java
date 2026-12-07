/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Unit tests for {@link AgentNode}.
 */
class AgentNodeTest {

	private final List<Prompt> prompts = new CopyOnWriteArrayList<>();

	private final ChatModel chatModel = new ChatModel() {
		@Override
		public ChatResponse call(Prompt prompt) {
			prompts.add(prompt);
			return new ChatResponse(List.of(new Generation(new AssistantMessage("answer"))));
		}
	};

	private static OverAllState stateOf(Map<String, Object> entries) {
		OverAllState state = new OverAllState();
		entries.forEach((k, v) -> {
			state.registerKeyAndStrategy(k, new ReplaceStrategy());
			state.updateState(Map.of(k, v));
		});
		return state;
	}

	@Test
	void worksWithoutToolsOrSystemPrompt() throws Exception {
		AgentNode node = AgentNode.builder()
			.chatClient(ChatClient.create(chatModel))
			.userPrompt("hello {name}")
			.outputKey("out")
			.build();

		Map<String, Object> result = node.apply(stateOf(Map.of("name", "Bob")));

		assertEquals("answer", result.get("out"));
		List<Message> messages = prompts.get(0).getInstructions();
		assertEquals(1, messages.size());
		assertInstanceOf(UserMessage.class, messages.get(0));
		assertEquals("hello Bob", messages.get(0).getText());
	}

	@Test
	void worksWithoutSystemPrompt() throws Exception {
		AgentNode node = AgentNode.builder()
			.chatClient(ChatClient.create(chatModel))
			.toolCallBacks(List.of())
			.userPrompt("hello")
			.outputKey("out")
			.build();

		assertEquals("answer", node.apply(new OverAllState()).get("out"));
		assertEquals(1, prompts.size());
	}

	@Test
	void systemPromptIsSentAsSystemMessage() throws Exception {
		AgentNode node = AgentNode.builder()
			.chatClient(ChatClient.create(chatModel))
			.toolCallBacks(List.of())
			.systemPrompt("You are a {role}.")
			.userPrompt("hello {name}")
			.outputKey("out")
			.build();

		Map<String, Object> result = node.apply(stateOf(Map.of("role", "helper", "name", "Bob")));

		assertEquals("answer", result.get("out"));
		List<Message> messages = prompts.get(0).getInstructions();
		assertEquals(2, messages.size());
		assertInstanceOf(SystemMessage.class, messages.get(0));
		assertEquals("You are a helper.", messages.get(0).getText());
		assertInstanceOf(UserMessage.class, messages.get(1));
		assertEquals("hello Bob", messages.get(1).getText());
	}

}
