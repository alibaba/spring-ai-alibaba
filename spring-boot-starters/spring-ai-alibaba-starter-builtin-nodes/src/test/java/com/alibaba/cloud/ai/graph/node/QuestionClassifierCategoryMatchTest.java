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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The classifier must return the category the model named, not whichever category name
 * happens to appear first somewhere in the answer, and must reject a named category it
 * cannot resolve to a single configured one.
 */
class QuestionClassifierCategoryMatchTest {

	private static final Map<String, String> CATEGORIES = new LinkedHashMap<>();

	static {
		CATEGORIES.put("shipping", "Shipping");
		CATEGORIES.put("returns", "Returns");
		CATEGORIES.put("billing", "Billing");
		CATEGORIES.put("account", "Account");
		CATEGORIES.put("warranty", "Warranty");
		CATEGORIES.put("other", "Other");
	}

	@Test
	void usesCategoryNameFieldEvenWhenKeywordsMentionOtherCategories() throws Exception {
		for (Map.Entry<String, String> chosen : CATEGORIES.entrySet()) {
			String answer = """
					```json
					{"keywords": ["Shipping", "Returns", "Billing", "Account", "Warranty", "Other"],
					"category_name": "%s"}
					```
					""".formatted(chosen.getValue());

			assertEquals(chosen.getKey(), classify(CATEGORIES, answer), "model chose " + chosen.getValue());
		}
	}

	@Test
	void prefersTheMostSpecificCategoryNameInPlainAnswers() throws Exception {
		Map<String, String> categories = new LinkedHashMap<>();
		categories.put("sales", "Sales");
		categories.put("presales", "Pre-Sales");

		assertEquals("presales", classify(categories, "Pre-Sales"));
		assertEquals("sales", classify(categories, "Sales"));
	}

	@Test
	void prefersTheExactNameWhenNamesDifferOnlyInCase() throws Exception {
		Map<String, String> categories = new LinkedHashMap<>();
		categories.put("lower", "us");
		categories.put("upper", "US");

		assertEquals("upper", classify(categories, "{\"category_name\": \"US\"}"));
		assertEquals("lower", classify(categories, "{\"category_name\": \"us\"}"));
		assertEquals("lower", classify(categories, "{\"category_name\":\"us\",\"keywords\":[\"US\"]}"));
	}

	@Test
	void ignoresCaseWhenOnlyOneNameMatches() throws Exception {
		assertEquals("billing", classify(CATEGORIES, "{\"keywords\": [\"Shipping\"], \"category_name\": \"billing\"}"));
	}

	@Test
	void rejectsAnUnknownCategoryNameInsteadOfRoutingByKeyword() {
		Map<String, String> categories = new LinkedHashMap<>();
		categories.put("billing", "Billing");
		categories.put("shipping", "Shipping");

		assertRejected(categories, "{\"category_name\":\"Unknown\",\"keywords\":[\"Billing\"]}");
	}

	@Test
	void rejectsACategoryNameThatMatchesSeveralNamesIgnoringCase() {
		Map<String, String> categories = new LinkedHashMap<>();
		categories.put("upper", "US");
		categories.put("lower", "us");

		assertRejected(categories, "{\"category_name\":\"Us\",\"keywords\":[\"US\"]}");
	}

	@Test
	void rejectsACategoryNameSharedBySeveralCategories() {
		Map<String, String> categories = new LinkedHashMap<>();
		categories.put("first", "Billing");
		categories.put("second", "Billing");

		assertRejected(categories, "{\"category_name\":\"Billing\"}");
	}

	@Test
	void rejectsAnEmptyOrNonStringCategoryNameInsteadOfRoutingByKeyword() {
		Map<String, String> categories = new LinkedHashMap<>();
		categories.put("billing", "Billing");
		categories.put("shipping", "Shipping");

		assertRejected(categories, "{\"category_name\":\"\",\"keywords\":[\"Billing\"]}");
		assertRejected(categories, "{\"category_name\":null,\"keywords\":[\"Billing\"]}");
		assertRejected(categories, "{\"category_name\":[\"Billing\"],\"keywords\":[]}");
	}

	@Test
	void searchesTheAnswerTextOnlyWhenItHasNoCategoryNameField() throws Exception {
		Map<String, String> categories = new LinkedHashMap<>();
		categories.put("billing", "Billing");
		categories.put("shipping", "Shipping");

		assertEquals("billing", classify(categories, "This question is about Billing."));
		assertEquals("shipping", classify(categories, "{\"category\": \"Shipping\", \"keywords\": []}"));
	}

	private static void assertRejected(Map<String, String> categories, String answer) {
		RuntimeException rejected = assertThrows(RuntimeException.class, () -> classify(categories, answer),
				"answer " + answer);
		assertTrue(rejected.getMessage().contains(answer), rejected.getMessage());
	}

	private static String classify(Map<String, String> categories, String answer) throws Exception {
		ChatModel chatModel = new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				return new ChatResponse(List.of(new Generation(new AssistantMessage(answer))));
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.just(call(prompt));
			}
		};
		QuestionClassifierNode node = QuestionClassifierNode.builder()
			.chatClient(ChatClient.builder(chatModel).build())
			.inputTextKey("input")
			.categories(categories)
			.outputKey("category")
			.build();

		return (String) node.apply(new OverAllState(Map.of("input", "Where is my invoice?"))).get("category");
	}

}
