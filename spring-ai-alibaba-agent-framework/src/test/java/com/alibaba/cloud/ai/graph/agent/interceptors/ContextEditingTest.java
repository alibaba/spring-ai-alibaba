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
package com.alibaba.cloud.ai.graph.agent.interceptors;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.TokenCounter;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.contextediting.ContextEditingInterceptor;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;

import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MediaPart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeTypeUtils;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Tests for ContextEditingInterceptor. Uses pre-constructed messages with
 * AssistantMessage (ToolCall) and ToolResponseMessage to trigger context compaction
 * without relying on a real model to perform tool calls.
 */
class ContextEditingTest {

	private static final String PLACEHOLDER = "[cleared]";

	/**
	 * Mock ChatModel that returns a simple text response with no tool calls,
	 * so the agent finishes after one call when given initial messages.
	 */
	private static class MockChatModel implements ChatModel {
		@Override
		public ChatResponse call(Prompt prompt) {
			return new ChatResponse(List.of(
					new Generation(new AssistantMessage("Task completed."))));
		}

		@Override
		public Flux<ChatResponse> stream(Prompt prompt) {
			return Flux.just(new ChatResponse(List.of(
					new Generation(new AssistantMessage("Task completed.")))));
		}
	}

	@Test
	void testContextEditingCompaction() throws Exception {
		ContextEditingInterceptor contextEditingInterceptor = ContextEditingInterceptor.builder()
				.trigger(180)
				.keep(1)
				.clearAtLeast(100)
				.build();

		ReactAgent agent = ReactAgent.builder()
				.name("single_agent")
				.model(new MockChatModel())
				.interceptors(contextEditingInterceptor)
				.saver(new MemorySaver())
				.build();

		List<Message> messages = buildMessagesWithToolCallsAndResponses();

		Optional<OverAllState> result = agent.invoke(messages);

		assertTrue(result.isPresent(), "Agent result should be present");
//		assertCompactionOccurred(result.get());
	}

	@Test
	void automaticEditingAccountsForPlaceholderTokens() {
		var interceptor = ContextEditingInterceptor.builder().trigger(20).keep(1).build();
		var recent = toolResponse("call-3", "search", "c".repeat(40));
		List<Message> messages = List.of(toolResponse("call-1", "search", "a".repeat(40)),
				toolResponse("call-2", "search", "b".repeat(40)), recent);

		// Each response costs 10 tokens. Replacing just one with "[cleared]" leaves 22.
		var edited = interceptMessages(interceptor, messages);
		assertEquals(2, countClearedToolResponses(edited));
		assertSame(recent, edited.get(2));
	}

	@Test
	void automaticEditingSkipsReplacementsThatSaveNoTokens() {
		var interceptor = ContextEditingInterceptor.builder().trigger(26).keep(1)
				.tokenCounter(TokenCounter.approximateMsgCounter(1)).build();
		var shortResult = toolResponse("call-1", "search", "done");
		var sameSize = toolResponse("call-2", "search", "available");
		var recent = toolResponse("call-4", "search", "last");
		List<Message> messages = List.of(shortResult, sameSize, toolResponse("call-3", "search", "b".repeat(40)), recent);

		var edited = interceptMessages(interceptor, messages);
		assertSame(shortResult, edited.get(0));
		assertSame(sameSize, edited.get(1));
		assertEquals(1, countClearedToolResponses(edited));
		assertSame(recent, edited.get(3));
	}

	private List<Message> interceptMessages(ContextEditingInterceptor interceptor, List<Message> messages) {
		var observed = new AtomicReference<List<Message>>();
		interceptor.interceptModel(ModelRequest.builder().messages(messages).build(), request -> {
			observed.set(request.getMessages());
			return ModelResponse.of(new AssistantMessage("done"));
		});
		return observed.get();
	}

	@Test
	void testContextEditingUsesConfiguredTokenCounterForCandidateBudget() {
		ContextEditingInterceptor contextEditingInterceptor = ContextEditingInterceptor.builder()
				.trigger(50)
				.keep(0)
				.clearAtLeast(100)
				.tokenCounter(messages -> messages.stream()
						.mapToInt(message -> message instanceof ToolResponseMessage ? 100 : 0)
						.sum())
				.build();
		List<Message> messages = List.of(
				new UserMessage("Use the tool responses."),
				toolResponse("call-1", "search", "a"),
				toolResponse("call-2", "search", "b"),
				toolResponse("call-3", "search", "c"));

		AtomicReference<ModelRequest> capturedRequest = new AtomicReference<>();
		contextEditingInterceptor.interceptModel(ModelRequest.builder().messages(messages).build(), request -> {
			capturedRequest.set(request);
			return ModelResponse.of(new AssistantMessage("Task completed."));
		});

		assertTrue(capturedRequest.get() != null, "Updated request should be passed to handler");
		assertEquals(1, countClearedToolResponses(capturedRequest.get().getMessages()));
	}

	@Test
	void testContextEditingUsesConfiguredTokenCounterForToolCallBudget() {
		ContextEditingInterceptor contextEditingInterceptor = ContextEditingInterceptor.builder()
				.trigger(50)
				.keep(0)
				.clearToolInputs(true)
				.clearAtLeast(100)
				.tokenCounter(messages -> messages.stream()
						.mapToInt(message -> message instanceof AssistantMessage ? 100 : 0)
						.sum())
				.build();
		List<Message> messages = List.of(
				new UserMessage("Use the tool calls."),
				assistantToolCall("call-1", "search", "a"),
				assistantToolCall("call-2", "search", "b"),
				assistantToolCall("call-3", "search", "c"));

		AtomicReference<ModelRequest> capturedRequest = new AtomicReference<>();
		contextEditingInterceptor.interceptModel(ModelRequest.builder().messages(messages).build(), request -> {
			capturedRequest.set(request);
			return ModelResponse.of(new AssistantMessage("Task completed."));
		});

		assertTrue(capturedRequest.get() != null, "Updated request should be passed to handler");
		assertEquals(1, countClearedToolCalls(capturedRequest.get().getMessages()));
	}

	@Test
	void clearsOldToolPartsAndRetainsTheirCorrelationAndUnrelatedParts() {
		var signature = new OpaquePayload("fixture", "signature", "value");
		var signedCall = new ToolCallPart(new AssistantMessage.ToolCall("signed", "function", "search", "{}"),
				signature, Map.of());
		var unsignedCall = ToolCallPart.of(new AssistantMessage.ToolCall("unsigned", "function", "search", "long input"));
		var media = MediaPart.of(Media.builder().mimeType(MimeTypeUtils.IMAGE_PNG).data("fixture").build());
		var reasoning = ReasoningPart.of("reasoning");
		var assistant = AssistantMessage.builder().parts(List.of(media, signedCall, reasoning, unsignedCall)).build();
		var failed = new ToolResultPart("unsigned", "search", List.of(media), true, null, Map.of("key", "#1"));
		var response = ToolResponseMessage.builder().result(failed).build();
		var interceptor = ContextEditingInterceptor.builder().trigger(0).keep(0).clearToolInputs(true)
				.clearAtLeast(100).build();

		var observed = new AtomicReference<List<Message>>();
		interceptor.interceptModel(ModelRequest.builder().messages(List.of(assistant, response)).build(), request -> {
			observed.set(request.getMessages());
			return ModelResponse.of(new AssistantMessage("done"));
		});

		var edited = assertInstanceOf(AssistantMessage.class, observed.get().get(0));
		assertEquals(List.of(media, signedCall, reasoning), edited.getParts().subList(0, 3));
		assertEquals("{}", edited.getToolCalls().get(1).arguments());
		var result = assertInstanceOf(ToolResponseMessage.class, observed.get().get(1)).getResults().get(0);
		assertEquals(List.of(TextPart.of(PLACEHOLDER)), result.content());
		assertEquals("unsigned", result.id());
		assertTrue(result.isError());
		assertEquals(failed.attributes(), result.attributes());
		assertSame(media, response.getResults().get(0).content().get(0));
	}

	/**
	 * Build a message list that exceeds the token trigger (180): UserMessage plus
	 * several AssistantMessage (with ToolCall) + ToolResponseMessage pairs.
	 * TokenCounter uses ~4 chars per token, so we need enough content to exceed 720 chars.
	 */
	private List<Message> buildMessagesWithToolCallsAndResponses() {
		List<Message> messages = new ArrayList<>();
		messages.add(new UserMessage("请先调用 poem 写诗，再调用 reviewer 润色。"));

		String longContent = "x".repeat(260);

		// Pair 1: poem tool call + response
		AssistantMessage.ToolCall toolCall1 = new AssistantMessage.ToolCall(
				"call-poem-1", "function", "poem",
				"{\"topic\":\"" + longContent + "\"}");
		messages.add(AssistantMessage.builder()
				.content("")
				.toolCalls(List.of(toolCall1))
				.build());
		messages.add(ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse(
						"call-poem-1", "poem", "Poem content: " + longContent)))
				.build());

		// Pair 2: reviewer tool call + response
		AssistantMessage.ToolCall toolCall2 = new AssistantMessage.ToolCall(
				"call-reviewer-1", "function", "reviewer",
				"{\"text\":\"" + longContent + "\"}");
		messages.add(AssistantMessage.builder()
				.content("")
				.toolCalls(List.of(toolCall2))
				.build());
		messages.add(ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse(
						"call-reviewer-1", "reviewer", "Reviewed: " + longContent)))
				.build());

		// Pair 3: another poem tool call + response (ensures total > trigger)
		AssistantMessage.ToolCall toolCall3 = new AssistantMessage.ToolCall(
				"call-poem-2", "function", "poem",
				"{\"topic\":\"second poem " + longContent + "\"}");
		messages.add(AssistantMessage.builder()
				.content("")
				.toolCalls(List.of(toolCall3))
				.build());
		messages.add(ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse(
						"call-poem-2", "poem", "Second poem: " + longContent)))
				.build());

		return messages;
	}

	@Test
	void excludedToolDoesNotPreventEditingItsBatchSibling() {
		var retainedCall = new AssistantMessage.ToolCall("a", "function", "lookup", "{\"key\":\"one\"}");
		var editableCall = new AssistantMessage.ToolCall("b", "function", "report", "{\"key\":\"two\"}");
		var calls = AssistantMessage.builder().toolCalls(List.of(retainedCall, editableCall)).build();
		var results = ToolResponseMessage.builder().responses(List.of(
				new ToolResponseMessage.ToolResponse("a", "lookup", "keep the lookup result"),
				new ToolResponseMessage.ToolResponse("b", "report", "r".repeat(400)))).build();
		var interceptor = ContextEditingInterceptor.builder().trigger(0).keep(0).clearAtLeast(1000)
				.clearToolInputs(true).excludeTools("lookup").build();

		var observed = new AtomicReference<List<Message>>();
		interceptor.interceptModel(ModelRequest.builder().messages(List.of(calls, results)).build(), request -> {
			observed.set(request.getMessages());
			return ModelResponse.of(new AssistantMessage("done"));
		});

		var editedCalls = assertInstanceOf(AssistantMessage.class, observed.get().get(0));
		assertSame(calls.getParts().get(0), editedCalls.getParts().get(0));
		assertEquals("{}", editedCalls.getToolCalls().get(1).arguments());
		var editedResults = assertInstanceOf(ToolResponseMessage.class, observed.get().get(1));
		assertSame(results.getResults().get(0), editedResults.getResults().get(0));
		assertEquals("b", editedResults.getResults().get(1).id());
		assertEquals(List.of(TextPart.of(PLACEHOLDER)), editedResults.getResults().get(1).content());
		assertEquals(editableCall.arguments(), calls.getToolCalls().get(1).arguments());
	}

	@Test
	void retainedResultsDoNotSpendTheClearingBudget() {
		var retained = new ToolResponseMessage.ToolResponse("a", "lookup", "x".repeat(8000));
		var editable = new ToolResponseMessage.ToolResponse("b", "report", "s".repeat(40));
		var mixed = ToolResponseMessage.builder().responses(List.of(retained, editable)).build();
		var later = toolResponse("c", "report", "y".repeat(4000));
		var tail = toolResponse("d", "report", "z".repeat(4000));

		var interceptor = ContextEditingInterceptor.builder().trigger(0).keep(0).clearAtLeast(1000)
				.excludeTools("lookup").build();
		var observed = new AtomicReference<List<Message>>();
		interceptor.interceptModel(ModelRequest.builder().messages(List.of(mixed, later, tail)).build(), request -> {
			observed.set(request.getMessages());
			return ModelResponse.of(new AssistantMessage("done"));
		});

		var first = assertInstanceOf(ToolResponseMessage.class, observed.get().get(0));
		assertSame(mixed.getResults().get(0), first.getResults().get(0));
		assertEquals(List.of(TextPart.of(PLACEHOLDER)), first.getResults().get(1).content());
		var second = assertInstanceOf(ToolResponseMessage.class, observed.get().get(1));
		assertEquals(List.of(TextPart.of(PLACEHOLDER)), second.getResults().get(0).content());
		assertSame(tail, observed.get().get(2));
	}

	@Test
	void retainedCallArgumentsDoNotSpendTheClearingBudget() {
		var retained = new AssistantMessage.ToolCall("a", "function", "lookup", "x".repeat(8000));
		var editable = new AssistantMessage.ToolCall("b", "function", "report", "s".repeat(40));
		var mixed = AssistantMessage.builder().toolCalls(List.of(retained, editable)).build();
		var later = assistantToolCall("c", "report", "y".repeat(4000));
		var interceptor = ContextEditingInterceptor.builder().trigger(0).keep(0).clearAtLeast(1000)
				.clearToolInputs(true).excludeTools("lookup").build();

		var observed = new AtomicReference<List<Message>>();
		interceptor.interceptModel(ModelRequest.builder().messages(List.of(mixed, later)).build(), request -> {
			observed.set(request.getMessages());
			return ModelResponse.of(new AssistantMessage("done"));
		});

		var first = assertInstanceOf(AssistantMessage.class, observed.get().get(0));
		assertEquals(retained, first.getToolCalls().get(0));
		assertEquals("{}", first.getToolCalls().get(1).arguments());
		var second = assertInstanceOf(AssistantMessage.class, observed.get().get(1));
		assertEquals("{}", second.getToolCalls().get(0).arguments());
	}

	private ToolResponseMessage toolResponse(String id, String name, String data) {
		return ToolResponseMessage.builder()
				.responses(List.of(new ToolResponseMessage.ToolResponse(id, name, data)))
				.build();
	}

	private AssistantMessage assistantToolCall(String id, String name, String arguments) {
		return AssistantMessage.builder()
				.content("")
				.toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments)))
				.build();
	}

	private int countClearedToolResponses(List<Message> messages) {
		int cleared = 0;
		for (Message msg : messages) {
			if (msg instanceof ToolResponseMessage trm) {
				for (ToolResponseMessage.ToolResponse response : trm.getResponses()) {
					if (PLACEHOLDER.equals(response.responseData())) {
						cleared++;
					}
				}
			}
		}
		return cleared;
	}

	private int countClearedToolCalls(List<Message> messages) {
		int cleared = 0;
		for (Message msg : messages) {
			if (msg instanceof AssistantMessage assistantMessage) {
				for (AssistantMessage.ToolCall toolCall : assistantMessage.getToolCalls()) {
					if ("{}".equals(toolCall.arguments())) {
						cleared++;
					}
				}
			}
		}
		return cleared;
	}

	private void assertCompactionOccurred(OverAllState state) {
		Optional<Object> messagesOpt = state.value("messages");
		assertTrue(messagesOpt.isPresent(), "State should contain messages");
		@SuppressWarnings("unchecked")
		List<Message> resultMessages = (List<Message>) messagesOpt.get();
		boolean hasCleared = false;
		for (Message msg : resultMessages) {
			if (msg instanceof ToolResponseMessage trm) {
				for (ToolResponseMessage.ToolResponse r : trm.getResponses()) {
					if (PLACEHOLDER.equals(r.responseData())) {
						hasCleared = true;
						break;
					}
				}
			}
			else if (msg instanceof AssistantMessage am && !am.getToolCalls().isEmpty()) {
				for (AssistantMessage.ToolCall tc : am.getToolCalls()) {
					if ("{}".equals(tc.arguments())) {
						hasCleared = true;
						break;
					}
				}
			}
			if (hasCleared) {
				break;
			}
		}
		assertTrue(hasCleared, "Context compaction should have replaced some tool content with placeholder");
	}
}
