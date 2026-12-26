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
package com.alibaba.cloud.ai.graph.agent.hooks.pii;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.messages.MessagesModelHook;
import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIDetectionException;
import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIDetectionHook;
import com.alibaba.cloud.ai.graph.agent.hook.pii.PIIType;
import com.alibaba.cloud.ai.graph.agent.hook.pii.RedactionStrategy;
import com.alibaba.cloud.ai.graph.state.ReplaceAllWith;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeTypeUtils;

import reactor.core.publisher.Flux;
import org.springframework.ai.chat.messages.Message;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PIIMessagePartsTest {

	private static final MediaPart IMAGE = MediaPart.of(Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG)
			.data("image fixture").build());

	private static final RunnableConfig CONFIG = RunnableConfig.builder().build();

	@Test
	void redactsAcrossTextPartsAndPreservesNestedResultParts() {
		var user = UserMessage.builder().parts(List.of(TextPart.of("Send to a@"), IMAGE,
				TextPart.of("example.test please"))).build();
		var result = new ToolResultPart("call", "lookup", List.of(TextPart.of("b@example.test"), IMAGE), true,
				null, Map.of("position", "#1"));
		var mediaOnly = new ToolResultPart(null, "image", List.of(IMAGE), false, null, Map.of());
		var tool = ToolResponseMessage.builder().results(List.of(result, mediaOnly)).build();
		var hook = PIIDetectionHook.builder().piiType(PIIType.EMAIL).applyToToolResults(true).build();

		var state = new OverAllState(Map.of("messages", List.of(user, tool)));
		var updated = MessagesModelHook.beforeModelAction(hook).apply(state, CONFIG).join();
		var messages = assertInstanceOf(ReplaceAllWith.class, updated.get("messages")).newValues();

		var editedUser = assertInstanceOf(UserMessage.class, messages.get(0));
		assertEquals(List.of(TextPart.of("Send to [REDACTED_EMAIL]"), IMAGE, TextPart.of(" please")),
				editedUser.getParts());
		var results = assertInstanceOf(ToolResponseMessage.class, messages.get(1)).getResults();
		assertEquals(List.of(TextPart.of("[REDACTED_EMAIL]"), IMAGE), results.get(0).content());
		assertTrue(results.get(0).isError());
		assertEquals(result.attributes(), results.get(0).attributes());
		assertSame(mediaOnly, results.get(1));
	}

	@Test
	void keepsTheSentenceAfterARedactedUrlInCjkProse() {
		var user = UserMessage.builder().parts(List.of(TextPart.of("访问 https://example.com/docs。请继续下一步。"))).build();
		var hook = PIIDetectionHook.builder().piiType(PIIType.URL).strategy(RedactionStrategy.REDACT).build();

		var state = new OverAllState(Map.of("messages", List.of(user)));
		var updated = MessagesModelHook.beforeModelAction(hook).apply(state, CONFIG).join();
		var messages = assertInstanceOf(ReplaceAllWith.class, updated.get("messages")).newValues();

		assertEquals(List.of(TextPart.of("访问 [REDACTED_URL]。请继续下一步。")),
				assertInstanceOf(UserMessage.class, messages.get(0)).getParts());
	}

	@Test
	void keepsTheClosingEmphasisAndTheTextAfterARedactedUrl() {
		assertEquals(List.of(TextPart.of("**[REDACTED_URL]**:please continue")),
				redactUrls("**https://example.com/docs**:please continue"));
	}

	@Test
	void redactsAnUnwrappedUrlWithAnAsteriskInFull() {
		assertEquals(List.of(TextPart.of("see [REDACTED_URL] now")), redactUrls("see https://example.com/a*b now"));
	}

	/**
	 * In the joined text the first URL runs on into the second one, which a part boundary
	 * splits inside its host. Both are redacted, with the token in the second one.
	 */
	@Test
	void redactsAUrlSplitAcrossTextPartsAfterAnotherUrl() {
		assertEquals(List.of(TextPart.of("[REDACTED_URL]"), TextPart.of(""), TextPart.of("")),
				redactUrls(TextPart.of("https://a.test/"), TextPart.of("https://exa"),
						TextPart.of("mple.com/reset?token=S")));
	}

	/**
	 * The first part alone already holds a host with two labels, but the host goes on in
	 * the next part and is redacted in full.
	 */
	@Test
	void redactsAHostSplitAcrossTextPartsAfterTwoLabels() {
		assertEquals(List.of(TextPart.of("[REDACTED_URL]"), TextPart.of(" now")),
				redactUrls(TextPart.of("https://www.ex"), TextPart.of("ample.com now")));
		assertEquals(List.of(TextPart.of("Open [REDACTED_URL]"), IMAGE, TextPart.of(" now")),
				redactUrls(TextPart.of("Open https://www.ex"), IMAGE, TextPart.of("ample.com/reset?token=S now")));
	}

	@Test
	void redactsAUrlSplitAfterItsHostAcrossTextParts() {
		assertEquals(List.of(TextPart.of("[REDACTED_URL]"), TextPart.of("")),
				redactUrls(TextPart.of("https://example.com"), TextPart.of("/reset?token=S")));
		assertEquals(List.of(TextPart.of("Reset: [REDACTED_URL]"), IMAGE, TextPart.of(" now")),
				redactUrls(TextPart.of("Reset: https://example.com/reset?to"), IMAGE, TextPart.of("ken=S now")));
	}

	@Test
	void redactsAUrlSplitAcrossToolResultItems() {
		assertEquals(List.of(TextPart.of("[REDACTED_URL]"), TextPart.of(" now")),
				redactToolResultUrls(TextPart.of("https://www.ex"), TextPart.of("ample.com now")));
		assertEquals(List.of(TextPart.of("1. [REDACTED_URL]"), TextPart.of("")),
				redactToolResultUrls(TextPart.of("1. https://example.com/reset?to"), TextPart.of("ken=S")));
	}

	/**
	 * Joined to the previous part, the scheme follows a letter or digit and does not start a
	 * URL, so each part is also scanned on its own. The previous part is kept.
	 */
	@Test
	void redactsAUrlThatStartsATextPartAfterALetterOrDigit() {
		String url = "https://example.com/reset?token=S";
		assertEquals(List.of(TextPart.of("Your reset link"), TextPart.of("[REDACTED_URL]")),
				redactUrls(TextPart.of("Your reset link"), TextPart.of(url)));
		assertEquals(List.of(TextPart.of("abc"), TextPart.of("[REDACTED_URL]")),
				redactUrls(TextPart.of("abc"), TextPart.of(url)));
		assertEquals(List.of(TextPart.of("Step 1"), TextPart.of("[REDACTED_URL] now")),
				redactUrls(TextPart.of("Step 1"), TextPart.of(url + " now")));
		assertEquals(List.of(TextPart.of("Your reset link"), IMAGE, TextPart.of(""), TextPart.of("[REDACTED_URL]")),
				redactUrls(TextPart.of("Your reset link"), IMAGE, TextPart.of(""), TextPart.of(url)));
	}

	@Test
	void redactsAUrlThatStartsAToolResultItemAfterALetterOrDigit() {
		assertEquals(List.of(TextPart.of("Your reset link"), TextPart.of("[REDACTED_URL]")),
				redactToolResultUrls(TextPart.of("Your reset link"), TextPart.of("https://example.com/reset?token=S")));
		assertEquals(List.of(TextPart.of("Step 1"), IMAGE, TextPart.of("[REDACTED_URL]")),
				redactToolResultUrls(TextPart.of("Step 1"), IMAGE, TextPart.of("https://example.com/reset?token=S")));
	}

	@Test
	void appliesEachStrategyToAUrlThatStartsATextPartAfterALetterOrDigit() {
		String url = "https://example.com/reset?token=S";
		assertEquals(List.of(TextPart.of("abc"), TextPart.of("*".repeat(url.length() - 4) + "en=S")),
				redactUrls(RedactionStrategy.MASK, TextPart.of("abc"), TextPart.of(url)));
		assertEquals(List.of(TextPart.of("abc"), TextPart.of(String.format("<url_hash:%08x>", url.hashCode()))),
				redactUrls(RedactionStrategy.HASH, TextPart.of("abc"), TextPart.of(url)));
		var message = UserMessage.builder().parts(List.of(TextPart.of("abc"), TextPart.of(url))).build();
		var hook = PIIDetectionHook.builder().piiType(PIIType.URL).strategy(RedactionStrategy.BLOCK).build();
		assertThrows(PIIDetectionException.class, () -> hook.beforeModel(List.of(message), CONFIG));
	}

	/**
	 * An emphasis run that opens in the previous part closes after the URL as it does in a
	 * single part: the joined text ends the URL before the closing run, and the scan of the
	 * URL's part on its own, which does not see the opening run, does not extend that match.
	 * A URL that only that scan finds is still redacted.
	 */
	@Test
	@Timeout(10)
	void keepsTheClosingEmphasisWhenItsOpeningRunIsInThePreviousPart() {
		String url = "https://example.com/docs";
		assertEquals(List.of(TextPart.of("**"), TextPart.of("[REDACTED_URL]**:please continue")),
				redactUrls(TextPart.of("**"), TextPart.of(url + "**:please continue")));
		assertEquals(List.of(TextPart.of("__"), TextPart.of("[REDACTED_URL]__ more")),
				redactUrls(TextPart.of("__"), TextPart.of(url + "__ more")));
		assertEquals(List.of(TextPart.of("See **"), IMAGE, TextPart.of("[REDACTED_URL]**:please continue")),
				redactUrls(TextPart.of("See **"), IMAGE, TextPart.of(url + "**:please continue")));
		assertEquals(List.of(TextPart.of("**"), TextPart.of("[REDACTED_URL]**:please continue"),
				TextPart.of("[REDACTED_URL]")),
				redactUrls(TextPart.of("**"), TextPart.of(url + "**:please continue"),
						TextPart.of("https://example.com/reset?token=S")));
		assertEquals(List.of(TextPart.of("**"), TextPart.of("*".repeat(url.length() - 4) + "docs**:please continue")),
				redactUrls(RedactionStrategy.MASK, TextPart.of("**"), TextPart.of(url + "**:please continue")));
	}

	@Test
	@Timeout(10)
	void keepsTheClosingEmphasisWhenItsOpeningRunIsInThePreviousToolResultItem() {
		assertEquals(List.of(TextPart.of("**"), TextPart.of("[REDACTED_URL]**:please continue")),
				redactToolResultUrls(TextPart.of("**"), TextPart.of("https://example.com/docs**:please continue")));
	}

	/**
	 * A URL at the end of a part takes the following text of the next part up to the next
	 * whitespace or URL-ending character.
	 */
	@Test
	void takesTheStartOfTheNextPartAfterAUrlAtTheEndOfAPart() {
		assertEquals(List.of(TextPart.of("Title A\n[REDACTED_URL]"), TextPart.of(" B\n[REDACTED_URL]")),
				redactUrls(TextPart.of("Title A\nhttps://a.test/x"), TextPart.of("Title B\nhttps://b.test/y")));
		assertEquals(List.of(TextPart.of("See [REDACTED_URL]"), TextPart.of(" B")),
				redactUrls(TextPart.of("See https://a.test"), TextPart.of("Title B")));
		assertEquals(List.of(TextPart.of("[REDACTED_URL]"), TextPart.of(" stuff")),
				redactUrls(TextPart.of("https://a.test/x"), TextPart.of("Title-B_and/more stuff")));
		assertEquals(List.of(TextPart.of("[REDACTED_URL]"), TextPart.of("")),
				redactUrls(TextPart.of("https://a.test/x"), TextPart.of("https://b.test/y")));
		assertEquals(List.of(TextPart.of("Docs: [REDACTED_URL]"), TextPart.of("。谢谢")),
				redactUrls(TextPart.of("Docs: https://example.com/docs"), TextPart.of("请总结以上内容。谢谢")));
		assertEquals(List.of(TextPart.of("See [REDACTED_URL]"), TextPart.of(" Title B")),
				redactUrls(TextPart.of("See https://a.test/x"), TextPart.of(" Title B")));
		assertEquals(List.of(TextPart.of("1. [REDACTED_URL]"), TextPart.of(" result")),
				redactToolResultUrls(TextPart.of("1. https://a.test/x"), TextPart.of("Next result")));
	}

	/**
	 * A single text part, even between media parts, is scanned once as before: there a
	 * scheme directly after a letter or digit does not start a URL.
	 */
	@Test
	void scansASingleTextPartOnceAsBefore() {
		var text = TextPart.of("Your reset linkhttps://example.com/reset?token=S");
		var user = UserMessage.builder().parts(List.of(IMAGE, text, IMAGE)).build();
		var hook = PIIDetectionHook.builder().piiType(PIIType.URL).strategy(RedactionStrategy.REDACT).build();

		var state = new OverAllState(Map.of("messages", List.of(user)));
		var updated = MessagesModelHook.beforeModelAction(hook).apply(state, CONFIG).join();
		var messages = updated.get("messages") instanceof ReplaceAllWith<?> replaced ? replaced.newValues()
				: (List<?>) updated.get("messages");

		assertEquals(List.of(IMAGE, text, IMAGE), assertInstanceOf(UserMessage.class, messages.get(0)).getParts());
	}

	/**
	 * A URL split inside its host is not a URL in either part alone, so it is still found
	 * in the joined text and redacted.
	 */
	@Test
	void redactsAUrlSplitInsideItsHostAcrossTextParts() {
		assertEquals(List.of(TextPart.of("Open [REDACTED_URL]"), IMAGE, TextPart.of(" now")),
				redactUrls(TextPart.of("Open https://exa"), IMAGE, TextPart.of("mple.com/reset?token=S now")));
	}

	private static List<?> redactUrls(String text) {
		return redactUrls(TextPart.of(text));
	}

	private static List<?> redactUrls(MessagePart... parts) {
		return redactUrls(RedactionStrategy.REDACT, parts);
	}

	private static List<?> redactUrls(RedactionStrategy strategy, MessagePart... parts) {
		var user = UserMessage.builder().parts(List.of(parts)).build();
		var hook = PIIDetectionHook.builder().piiType(PIIType.URL).strategy(strategy).build();

		var state = new OverAllState(Map.of("messages", List.of(user)));
		var updated = MessagesModelHook.beforeModelAction(hook).apply(state, CONFIG).join();
		var messages = assertInstanceOf(ReplaceAllWith.class, updated.get("messages")).newValues();
		return assertInstanceOf(UserMessage.class, messages.get(0)).getParts();
	}

	private static List<?> redactToolResultUrls(MessagePart... items) {
		var result = new ToolResultPart("call", "search", List.of(items), false, null, Map.of());
		var tool = ToolResponseMessage.builder().results(List.of(result)).build();
		var hook = PIIDetectionHook.builder().piiType(PIIType.URL).applyToToolResults(true).build();

		var state = new OverAllState(Map.of("messages", List.of(tool)));
		var updated = MessagesModelHook.beforeModelAction(hook).apply(state, CONFIG).join();
		var messages = assertInstanceOf(ReplaceAllWith.class, updated.get("messages")).newValues();
		return assertInstanceOf(ToolResponseMessage.class, messages.get(0)).getResults().get(0).content();
	}

	@Test
	void keepsAssistantReasoningAndTheSignedToolCallDuringOutputRedaction() {
		var reasoning = ReasoningPart.of("thinking");
		var signed = new ToolCallPart(new AssistantMessage.ToolCall("c", "function", "lookup", "{}"),
				new OpaquePayload("fixture", "signature", "value"), Map.of());
		var message = AssistantMessage.builder().parts(List.of(reasoning, TextPart.of("a@example.test"), signed)).build();
		var hook = PIIDetectionHook.builder().piiType(PIIType.EMAIL).applyToOutput(true).build();

		var updated = MessagesModelHook.afterModelAction(hook)
				.apply(new OverAllState(Map.of("messages", List.of(message))), CONFIG).join();
		var messages = assertInstanceOf(ReplaceAllWith.class, updated.get("messages")).newValues();
		assertEquals(List.of(reasoning, TextPart.of("[REDACTED_EMAIL]"), signed),
				assertInstanceOf(AssistantMessage.class, messages.get(0)).getParts());
	}

	@Test
	void redactsTheModelValueExposedUnderAnOutputKey() throws Exception {
		var hook = PIIDetectionHook.builder().piiType(PIIType.EMAIL).applyToOutput(true).build();
		var agent = ReactAgent.builder().name("pii-output").hooks(List.of(hook)).outputKey("answer")
				.model(prompt -> new ChatResponse(List.of(new Generation(new AssistantMessage("a@example.test")))))
				.build();

		assertEquals("[REDACTED_EMAIL]", agent.call("reply").getText());
	}

	@Test
	void releasesOnlyRedactedOutputWhenTheMatchSpansStreamChunks() throws Exception {
		var agent = streamingAgent(RedactionStrategy.REDACT);
		var messages = agent.streamMessages("reply").map(Message::getText).collectList().block(Duration.ofSeconds(5));
		assertEquals(List.of("Send to [REDACTED_EMAIL] please"), messages);
	}

	@Test
	void blocksBeforeAnyAssistantChunkIsPublished() throws Exception {
		var agent = streamingAgent(RedactionStrategy.BLOCK);
		var signals = agent.streamMessages("reply").materialize().collectList().block(Duration.ofSeconds(5));
		assertEquals(1, signals.size());
		assertTrue(signals.get(0).isOnError());
		assertInstanceOf(PIIDetectionException.class, signals.get(0).getThrowable());
	}

	private static ReactAgent streamingAgent(RedactionStrategy strategy) {
		var hook = PIIDetectionHook.builder().piiType(PIIType.EMAIL).strategy(strategy).applyToOutput(true).build();
		return ReactAgent.builder().name("pii-stream").hooks(List.of(hook)).model(new ChatModel() {
			@Override
			public ChatResponse call(Prompt prompt) {
				throw new AssertionError("The agent should still use the streaming model");
			}

			@Override
			public Flux<ChatResponse> stream(Prompt prompt) {
				return Flux.just(
						new ChatResponse(List.of(new Generation(new AssistantMessage("Send to a@")))),
						new ChatResponse(List.of(new Generation(new AssistantMessage("example.test please")))));
			}
		}).build();
	}

	@Test
	void blocksSplitSensitiveTextBeforeModel() {
		var message = UserMessage.builder().parts(List.of(TextPart.of("user@"), IMAGE, TextPart.of("example.test"))).build();
		var hook = PIIDetectionHook.builder().piiType(PIIType.EMAIL).strategy(RedactionStrategy.BLOCK).build();
		assertThrows(PIIDetectionException.class, () -> hook.beforeModel(List.of(message), CONFIG));
	}

}
