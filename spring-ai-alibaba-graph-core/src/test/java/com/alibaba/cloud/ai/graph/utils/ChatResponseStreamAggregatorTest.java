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

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class ChatResponseStreamAggregatorTest {

	@Test
	void preservesRepeatedQuotesAndBracesInStreamedToolArguments() {
		var aggregated = aggregateToolArguments("{\"city\":\"", "Beijing", "\"", "}");
		assertEquals("{\"city\":\"Beijing\"}", aggregated);
	}

	@Test
	void preservesRepeatedDigitsAndValuesInStreamedToolArguments() {
		assertEquals("{\"count\":100}", aggregateToolArguments("{\"count\":", "1", "0", "0", "}"));
		assertEquals("{\"from\":\"NYC\",\"to\":\"NYC\"}",
				aggregateToolArguments("{\"from\":\"NYC\",\"to\":\"", "NYC", "\"}"));
	}

	@Test
	void preservesNestedBracesAndPrefixContainingFragments() {
		assertEquals("{\"a\":{\"b\":1}}", aggregateToolArguments("{\"a\":", "{", "\"b\":1}", "}"));
		assertEquals("{\"a\":\"{\"}", aggregateToolArguments("{", "\"a\":\"{\"}"));
		assertEquals("{\"a\":{\"a\":1}}", aggregateToolArguments("{\"a\":", "{\"a\":1}}"));
	}

	@Test
	void preservesWhitespaceOnlyTokensInsideStreamedToolArguments() {
		assertEquals("{\"msg\":\"hello world\"}", aggregateToolArguments("{\"msg\":\"hello", " ", "world\"}"));
	}

	@Test
	void deduplicatesCumulativeAndRepeatedFinalToolArgumentSnapshots() {
		assertEquals("{\"city\":\"Beijing\"}", aggregateToolArguments("{\"city\":\"Bei", "{\"city\":\"Beijing\"}"));
		assertEquals("{\"city\":\"Beijing\"}",
				aggregateToolArguments("{\"city\":\"Beijing\"}", "{\"city\":\"Beijing\"}"));
		assertEquals("{\"city\":\"Beijing\"}", aggregateToolArguments("", "{\"city\":\"Beijing\"}", ""));
	}

	private static String aggregateToolArguments(String... fragments) {
		List<ChatResponse> chunks = Arrays.stream(fragments).map(fragment -> {
			ToolCall call = new ToolCall("call_1", "function", "lookup", fragment);
			AssistantMessage message = AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
			return new ChatResponse(List.of(new Generation(message, ChatGenerationMetadata.NULL)));
		}).toList();

		ChatResponse aggregated = ChatResponseStreamAggregator.aggregate(Flux.fromIterable(chunks), false).block();
		assertNotNull(aggregated);
		assertEquals(1, aggregated.getResult().getOutput().getToolCalls().size());
		return aggregated.getResult().getOutput().getToolCalls().get(0).arguments();
	}

}
