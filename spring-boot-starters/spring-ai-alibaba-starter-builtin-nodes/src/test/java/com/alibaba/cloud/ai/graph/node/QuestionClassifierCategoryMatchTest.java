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
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertAll;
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

	// Each escape is checked in strict JSON and in the few-shot form, which has no comma
	// after "keywords".

	@Test
	void decodesAnEscapedSlashInTheCategoryName() throws Exception {
		Map<String, String> paths = new LinkedHashMap<>();
		paths.put("billing", "/billing");
		paths.put("shipping", "Shipping");

		assertEquals("billing", classify(paths, "{\"category_name\":\"\\/billing\"}"));
		assertEquals("billing", classify(paths, "{\"keywords\": [\"Shipping\"]\n\"category_name\": \"\\/billing\"}"));
	}

	@Test
	void decodesUnicodeEscapesInTheCategoryName() throws Exception {
		Map<String, String> categories = new LinkedHashMap<>();
		categories.put("returns", "\u9000\u8d27");
		categories.put("other", "\u5176\u4ed6");

		assertEquals("returns",
				classify(categories, "{\"keywords\":[\"\u5176\u4ed6\"],\"category_name\":\"\\u9000\\u8d27\"}"));
		assertEquals("returns",
				classify(categories, "{\"keywords\": [\"\u5176\u4ed6\"]\n\"category_name\": \"\\u9000\\u8d27\"}"));
		assertEquals("billing", classify(billingAndShipping(), "{\"category_name\":\"\\u0042illing\"}"));
	}

	@Test
	void decodesEscapedQuotesAndBackslashesInTheCategoryName() throws Exception {
		Map<String, String> categories = new LinkedHashMap<>();
		categories.put("vip", "\"VIP\" customers");
		categories.put("plain", "VIP");

		assertEquals("vip", classify(categories, "{\"category_name\":\"\\\"VIP\\\" customers\",\"keywords\":[\"VIP\"]}"));
		assertEquals("vip", classify(categories, "{\"keywords\": [\"VIP\"]\n\"category_name\": \"\\\"VIP\\\" customers\"}"));

		Map<String, String> paths = new LinkedHashMap<>();
		paths.put("temp", "C:\\temp");
		paths.put("other", "Other");
		assertEquals("temp", classify(paths, "{\"category_name\":\"C:\\\\temp\"}"));
		assertEquals("temp", classify(paths, "{\"keywords\": [\"Other\"]\n\"category_name\": \"C:\\\\temp\"}"));
	}

	@Test
	void ignoresTheFieldNameInTextBeforeTheAnswer() throws Exception {
		Map<String, String> categories = billingAndShipping();
		String strict = "{\"keywords\":[\"refund\"],\"category_name\":\"Billing\"}";
		String fewShot = "```json\n{\"keywords\": [\"refund\"]\n\"category_name\": \"Billing\"}\n```";

		assertEquals("billing",
				classify(categories, "<think>Maybe category_name: \"Shipping\"? No, it is a refund.</think>\n" + fewShot));
		assertEquals("billing", classify(categories,
				"<think>I will write {keywords, category_name: \"Shipping\"} first... no</think>\n" + strict));
		assertEquals("billing",
				classify(categories, "<think>The keywords point to money. category_name: Billing.</think>\n" + fewShot));
		assertEquals("billing", classify(categories,
				"<think>Should I set 'category_name': 'Shipping'? No, it is a refund.</think>\n" + strict));
		assertEquals("billing", classify(categories,
				"<think>Should I set 'category_name': 'Shipping'? No, it is a refund.</think>\n" + fewShot));
		assertEquals("billing", classify(categories,
				"<think>Draft: {'category_name': 'Shipping'}. Wait, it is a refund, so Billing.</think>\n" + fewShot));
		assertEquals("billing",
				classify(categories, "<think>\"Category_Name\": \"Shipping\"? no, refund.</think>\n" + strict));
		assertEquals("billing", classify(categories,
				"Here is the result with the category_name: field filled in.\n{\"keywords\": [\"Shipping\"]\n\"category_name\": \"Billing\"}"));
		assertEquals("billing", classify(categories,
				"Here is the JSON with 'keywords' and 'category_name':\n```json\n" + strict + "\n```"));
		assertEquals("billing",
				classify(categories, "{\"keywords\": [\"category_name: Shipping\"]\n\"category_name\": \"Billing\"}"));
	}

	@Test
	void searchesAnAnswerWithoutTheQuotedKeyAsText() throws Exception {
		Map<String, String> categories = billingAndShipping();
		assertEquals("billing", classify(categories, "category_name: Billing."));
		assertEquals("billing", classify(categories, "category_name: **Billing**"));
		assertEquals("billing", classify(categories, "category_name: Billing # money"));
		// Both names occur in the text, and the longer one wins.
		assertEquals("shipping", classify(categories, "category_name: Billing\nkeywords: Shipping"));

		Map<String, String> padded = new LinkedHashMap<>();
		padded.put("first", "Billing");
		padded.put("second", " Billing");
		assertEquals("first", classify(padded, "Billing"));
		assertRejected(padded, "{\"category_name\":\"Billing\"}");
	}

	@Test
	void usesTheFirstCategoryNameKey() throws Exception {
		assertEquals("shipping", classify(billingAndShipping(), "{\"category_name\":\"Shipping\",\"category_name\":\"Billing\"}"));
		assertEquals("shipping",
				classify(billingAndShipping(), "{\"result\":{\"category_name\":\"Shipping\"},\"category_name\":\"Billing\"}"));
	}

	@Test
	@Timeout(10)
	void skipsAQuotedKeyMentionWithoutAValue() {
		Map<String, String> categories = billingAndShipping();
		// The keywords name Shipping, the longer name, so a search of the text would not give Billing.
		String strict = "{\"keywords\":[\"Shipping\"],\"category_name\":\"Billing\"}";
		String fewShot = "```json\n{\"keywords\": [\"Shipping\"]\n\"category_name\": \"Billing\"}\n```";

		assertAll(
				() -> assertEquals("billing",
						classify(categories, "The \"category_name\": field is set below.\n{\"category_name\":\"Billing\"}")),
				() -> assertEquals("billing", classify(categories, "The \"category_name\": field is set below.\n" + fewShot)),
				() -> assertEquals("billing",
						classify(categories, "<think>I must fill the \"category_name\": field.</think>\n" + strict)),
				() -> assertEquals("billing",
						classify(categories, "<think>I must fill the \"category_name\": field.</think>\n" + fewShot)),
				() -> assertEquals("billing",
						classify(categories, "Here is the JSON with \"keywords\" and \"category_name\":\n" + fewShot)));
	}

	@Test
	@Timeout(10)
	void usesALaterKeyWhenAnEarlierOneHasANonStringValue() {
		Map<String, String> categories = billingAndShipping();

		assertAll(
				() -> assertEquals("billing", classify(categories,
						"{\"category_name\":[\"Shipping\"],\"result\":{\"keywords\":[\"Shipping\"],\"category_name\":\"Billing\"}}")),
				() -> assertEquals("billing", classify(categories,
						"{\"category_name\": null\n\"keywords\": [\"Shipping\"]\n\"category_name\": \"Billing\"}")));
	}

	@Test
	@Timeout(10)
	void stopsAtTheFirstKeyWithAStringValueAfterAMention() {
		Map<String, String> categories = billingAndShipping();
		String mention = "The \"category_name\": field is set below.\n";

		assertAll(
				() -> assertEquals("shipping",
						classify(categories, mention + "{\"category_name\":\"Shipping\",\"category_name\":\"Billing\"}")),
				() -> assertEquals("shipping", classify(categories,
						mention + "{\"result\":{\"category_name\":\"Shipping\"},\"category_name\":\"Billing\"}")),
				() -> assertRejected(categories, mention + "{\"category_name\":\"Unknown\",\"category_name\":\"Billing\"}"));
	}

	@Test
	@Timeout(10)
	void aStringValueBeforeTheAnswerStillDecides() throws Exception {
		Map<String, String> categories = billingAndShipping();
		String strict = "{\"keywords\":[\"refund\"],\"category_name\":\"Billing\"}";

		assertEquals("shipping", classify(categories,
				"<think>Draft: {\"category_name\": \"Shipping\"}. Wait, it is a refund.</think>\n" + strict));
		assertRejected(categories, "<think>Draft: {\"category_name\": \"\"}</think>\n" + strict);
		assertRejected(categories, "The \"category_name\": \"?\" is set below.\n" + strict);
	}

	@Test
	@Timeout(10)
	void stillRejectsWhenNoCategoryNameKeyHasAStringValue() {
		Map<String, String> categories = billingAndShipping();

		assertRejected(categories, "{\"category_name\": [\"Billing\"], \"keywords\": [\"Billing\"]}");
		assertRejected(categories, "The \"category_name\": field is missing. It is about Billing.");
		assertRejected(categories, "The \"category_name\": field is set below.\n{\"category_name\": [\"Billing\"]}");
		assertRejected(categories, "{\"category_name\": null}\n{\"category_name\": Billing}");
		assertRejected(categories, "<think>The \"category_name\": field.</think>\n{\"category_name\":\"Billing");
	}

	@Test
	void matchesANameWithABackslashThatTheModelDidNotEscape() throws Exception {
		Map<String, String> paths = new LinkedHashMap<>();
		paths.put("temp", "C:\\temp");
		paths.put("data", "C:\\data");
		paths.put("root", "C:\\");
		paths.put("other", "Other");
		// Read as JSON, "C:\temp" holds a tab, "C:\data" is invalid and "C:\" has no end.
		assertEquals("temp", classify(paths, "{\"category_name\":\"C:\\temp\"}"));
		assertEquals("temp", classify(paths, "{\"keywords\": [\"Other\"]\n\"category_name\": \"C:\\temp\"}"));
		assertEquals("data", classify(paths, "{\"category_name\":\"C:\\data\"}"));
		assertEquals("root", classify(paths, "{\"category_name\":\"C:\\\"}"));
		assertEquals("root", classify(paths, "{\"category_name\":\"C:\\\",\"keywords\":[\"Other\"]}"));

		// A raw tab inside a JSON string is invalid JSON.
		assertEquals("billing", classify(billingAndShipping(), "{\"keywords\":[\"Shipping\"],\"category_name\":\"Billing\t\"}"));
	}

	@Test
	void stillRejectsAValueThatIsNotExactlyACategoryName() {
		Map<String, String> categories = billingAndShipping();
		assertRejected(categories, "{\"category_name\":\"Billing.\"}");
		assertRejected(categories, "{\"category_name\":\"Billing question\"}");
		assertRejected(categories, "{\"category_name\":\"'Billing'\"}");
		assertRejected(categories, "{\"category_name\":\"\\\"Billing\\\"\"}");
		assertRejected(categories, "{\"category_name\": Billing}");
		assertRejected(categories, "{\"keywords\":[],\"category_name\":\"Billing");

		Map<String, String> numbers = new LinkedHashMap<>();
		numbers.put("one", "1");
		numbers.put("two", "2");
		assertRejected(numbers, "{\"category_name\": 1}");
		assertRejected(numbers, "{\"keywords\": []\n\"category_name\": 1\n}");
	}

	@Test
	void findsTheFieldOnlyWhereItIsAKey() throws Exception {
		assertEquals("billing",
				classify(billingAndShipping(), "{\"keywords\":[\"category_name: Shipping\"],\"category_name\":\"Billing\"}"));
		assertEquals("billing", classify(billingAndShipping(), "[{\"keywords\":[\"Shipping\"],\"category_name\":\"Billing\"}]"));
		assertEquals("shipping", classify(billingAndShipping(), "{\"sub_category_name\":\"Unknown\",\"keywords\":[\"Shipping\"]}"));
	}

	@Test
	void handlesLongAnswers() throws Exception {
		Map<String, String> categories = billingAndShipping();
		String strict = "{\"keywords\":[\"refund\"],\"category_name\":\"Billing\"}";
		assertEquals("billing", classify(categories, "{".repeat(60_000) + strict));
		assertEquals("billing", classify(categories, "{\"a\":\"x".repeat(60_000) + strict));

		// A StackOverflowError here would fail assertRejected, which expects a RuntimeException.
		assertRejected(categories, "{\"category_name\":\"" + "\\/".repeat(200_000) + "\"}");
		assertRejected(categories, "{\"category_name\":\"Billing" + " and more".repeat(50_000));
	}

	private static Map<String, String> billingAndShipping() {
		Map<String, String> categories = new LinkedHashMap<>();
		categories.put("billing", "Billing");
		categories.put("shipping", "Shipping");
		return categories;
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
