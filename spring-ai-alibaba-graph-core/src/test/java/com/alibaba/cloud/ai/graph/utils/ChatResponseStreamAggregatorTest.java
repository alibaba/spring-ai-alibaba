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
package com.alibaba.cloud.ai.graph.utils;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ChatResponseStreamAggregatorTest {

	@Test
	void mergesReasoningInOrderForEachSubscription() {
		var chunks = Flux.just(chunk("", Map.of("reasoningContent", "first")),
				chunk("", Map.of()), chunk("", Map.of("reasoningContent", " second")),
				chunk("answer", Map.of()));
		var result = ChatResponseStreamAggregator.aggregate(chunks, true);

		for (int i = 0; i < 2; i++) {
			AssistantMessage message = result.block().getResult().getOutput();
			assertEquals("first second", message.getMetadata().get("reasoningContent"));
			assertEquals("answer", message.getText());
		}
	}

	@Test
	void distinguishesEmptyReasoningFromMissingReasoning() {
		var answer = chunk("answer", Map.of());
		var empty = Flux.just(chunk("", Map.of("reasoningContent", "")), answer);
		var missing = Flux.just(chunk("", Map.of()), answer);

		assertEquals("", ChatResponseStreamAggregator.aggregate(empty, true).block()
				.getResult().getOutput().getMetadata().get("reasoningContent"));
		assertFalse(ChatResponseStreamAggregator.aggregate(missing, true).block()
				.getResult().getOutput().getMetadata().containsKey("reasoningContent"));
	}

	@Test
	void keepsOnlyCurrentMetadataWhenMergingIsDisabled() {
		var chunks = Flux.just(chunk("", Map.of("reasoningContent", "first")),
				chunk("answer", Map.of("reasoningContent", "last")));

		var message = ChatResponseStreamAggregator.aggregate(chunks, false).block().getResult().getOutput();
		assertEquals("last", message.getMetadata().get("reasoningContent"));
	}

	private static ChatResponse chunk(String content, Map<String, Object> metadata) {
		var message = AssistantMessage.builder().content(content).properties(metadata).build();
		return new ChatResponse(List.of(new Generation(message)));
	}

}
