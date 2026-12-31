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
package com.alibaba.cloud.ai.graph.agent.hook;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TokenCounterTest {

	@Test
	void shortConversationStillConsumesTokens() {
		TokenCounter counter = TokenCounter.approximateMsgCounter();

		assertEquals(2, counter.countTokens(List.of(new UserMessage("hi"), new AssistantMessage("ok"))));
	}

	@Test
	void countsShortToolArgumentsAndResponses() {
		AssistantMessage call = AssistantMessage.builder()
			.toolCalls(List.of(new AssistantMessage.ToolCall("id", "function", "status", "{}")))
			.build();
		ToolResponseMessage reply = ToolResponseMessage.builder()
			.responses(List.of(new ToolResponseMessage.ToolResponse("id", "status", "ok")))
			.build();

		assertEquals(2, TokenCounter.approximateMsgCounter().countTokens(List.of(call, reply)));
	}

	@Test
	void roundsUpPartialTokensButDoesNotChargeForEmptyText() {
		TokenCounter counter = TokenCounter.approximateMsgCounter(3);

		assertEquals(3, counter.countTokens(List.of(new UserMessage("abc"), new AssistantMessage("abcd"),
				new AssistantMessage(""))));
	}

	@Test
	void rejectsInvalidRatiosWhenCreatingTheCounter() {
		assertThrows(IllegalArgumentException.class, () -> TokenCounter.approximateMsgCounter(0));
		assertThrows(IllegalArgumentException.class, () -> TokenCounter.approximateMsgCounter(-1));
	}

}
