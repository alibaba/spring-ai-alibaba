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
package com.alibaba.cloud.ai.graph.agent;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.context.CheckpointContextCompaction;
import com.alibaba.cloud.ai.graph.agent.extension.file.FilesystemBackend;
import com.alibaba.cloud.ai.graph.agent.extension.file.WriteResult;
import com.alibaba.cloud.ai.graph.agent.extension.interceptor.LargeResultEvictionInterceptor;
import com.alibaba.cloud.ai.graph.agent.hook.summarization.SummarizationHook;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.GuardrailRefusal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentContextFailureTest {

	@ParameterizedTest
	@MethodSource("incompleteSummaries")
	void incompleteSummaryPreservesToolHistory(Generation summary) throws Exception {
		var call = new AssistantMessage.ToolCall("first", "function", "lookup", "{}");
		var result = new ToolResponseMessage.ToolResponse("first", "lookup", "order confirmed");
		List<Message> history = List.of(new UserMessage("check order"),
				AssistantMessage.builder().toolCalls(List.of(call)).build(),
				ToolResponseMessage.builder().responses(List.of(result)).build(), new AssistantMessage("confirmed"),
				new UserMessage("what was the result?"));
		var summaries = new AtomicInteger();
		var hook = SummarizationHook.builder().model(prompt -> {
			summaries.incrementAndGet();
			return new ChatResponse(List.of(summary));
		}).maxTokensBeforeSummary(1).messagesToKeep(1).build();
		var sent = new AtomicReference<List<Message>>();
		ChatModel model = prompt -> {
			sent.set(List.copyOf(prompt.getInstructions()));
			return response("done");
		};
		var agent = ReactAgent.builder().name("context").model(model).hooks(hook).build();
		var config = RunnableConfig.builder().addMetadata("_stream_", false).build();

		var state = agent.invoke(history, config).orElseThrow();
		assertThat(summaries).hasValue(1);
		assertThat(sent.get()).containsExactlyElementsOf(history);
		assertThat(state.<List<Message>>value("messages").orElseThrow()).startsWith(history.toArray(Message[]::new));
	}

	@ParameterizedTest
	@MethodSource("incompleteSummaries")
	void incompleteSummaryDoesNotReplaceThePriorCheckpointSummary(Generation summary) {
		var calls = new AtomicInteger();
		ChatModel model = prompt -> calls.incrementAndGet() == 1 ? response("prior summary")
				: new ChatResponse(List.of(summary));
		var policy = CheckpointContextCompaction.builder(model, 140).keepRecentTurns(1).build();
		var early = new UserMessage("first requirement ".repeat(80));
		var later = new UserMessage("second requirement ".repeat(80));
		var answer = new AssistantMessage("noted");
		var first = policy.prepare(List.of(early, answer, later), null);
		assertThat(first.checkpointUpdate()).isNotEmpty();

		var current = new UserMessage("next turn");
		var next = policy.prepare(List.of(early, answer, later, answer, current), first.checkpointUpdate());

		assertThat(calls).hasValue(2);
		assertThat(next.checkpointUpdate()).isEmpty();
		assertThat(next.messages()).containsExactly(first.messages().get(0), later, answer, current);
	}

	@ParameterizedTest
	@ValueSource(strings = { "stop", "provider_specific" })
	void usesTheSelectedSummaryEvenWhenAnotherCandidateIsFiltered(String reason) {
		var metadata = ChatGenerationMetadata.builder().finishReason(reason).build();
		var selected = new Generation(new AssistantMessage("selected summary"), metadata);
		var response = new ChatResponse(List.of(selected, GuardrailRefusal.generation("refused")));
		var policy = CheckpointContextCompaction.builder(prompt -> response, 140).keepRecentTurns(1).build();

		var context = policy.prepare(List.of(new UserMessage("first requirement ".repeat(80)),
				new AssistantMessage("noted"), new UserMessage("next turn")), null);
		assertThat(context.checkpointUpdate()).containsEntry("text", "selected summary");
	}

	private static Stream<Generation> incompleteSummaries() {
		var partial = new AssistantMessage("partial summary");
		var call = new AssistantMessage.ToolCall("next", "function", "lookup", "{}");
		return Stream.of(new Generation(partial, ChatGenerationMetadata.builder().finishReason("length").build()),
				GuardrailRefusal.generation("cannot summarize"),
				new Generation(partial,
						ChatGenerationMetadata.builder().finishReasonCategory(FinishReasonCategory.TOOL_CALL).build()),
				new Generation(AssistantMessage.builder().content("checking").toolCalls(List.of(call)).build()));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void summaryFailureOrBlankResultPreservesTheHistory(boolean failure) throws Exception {
		List<Message> history = List.of(new UserMessage("original question"),
				new AssistantMessage("original answer"), new UserMessage("new question"));
		ChatModel summaryModel = prompt -> {
			if (failure) {
				throw new IllegalStateException("summary unavailable");
			}
			return response(" ");
		};
		ChatModel model = prompt -> {
			assertThat(prompt.getInstructions()).extracting(Message::getText)
				.containsExactly("original question", "original answer", "new question");
			return response("done");
		};
		var hook = SummarizationHook.builder().model(summaryModel).maxTokensBeforeSummary(1).messagesToKeep(1).build();
		var agent = ReactAgent.builder().name("context").model(model).hooks(hook).build();
		var config = RunnableConfig.builder().addMetadata("_stream_", false).build();

		var state = agent.invoke(history, config).orElseThrow();
		assertThat(state.value("messages")).hasValueSatisfying(messages ->
			assertThat((List<?>) messages).hasSize(history.size() + 1));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void preservesToolResultWhenTheBackendCannotWrite(boolean throwsException) {
		var backend = mock(FilesystemBackend.class);
		when(backend.write(anyString(), anyString())).thenAnswer(invocation -> {
			if (throwsException) {
				throw new IllegalStateException("backend unavailable");
			}
			return new WriteResult(null, "backend unavailable", null);
		});
		var interceptor = LargeResultEvictionInterceptor.builder().backend(backend).toolTokenLimitBeforeEvict(1)
			.build();
		var request = ToolCallRequest.builder().toolName("lookup").toolCallId("call").build();
		var original = ToolCallResponse.builder().toolName("lookup").toolCallId("call")
			.content("large result".repeat(120)).status(ToolCallResponse.SUCCESS_STATUS)
			.metadata(Map.of("origin", "lookup")).build();

		assertThat(interceptor.interceptToolCall(request, ignored -> original)).isSameAs(original);
	}

	@Test
	void usesTheBackendConfirmedPathAndPreservesToolMetadata() {
		var backend = mock(FilesystemBackend.class);
		when(backend.write(anyString(), anyString())).thenReturn(new WriteResult("/archive/confirmed", null, null));
		var request = ToolCallRequest.builder().toolName("lookup").toolCallId("call").build();
		var original = ToolCallResponse.builder().toolName("lookup").toolCallId("call")
			.content("large result".repeat(120)).metadata(Map.of("origin", "lookup")).build();
		var interceptor = LargeResultEvictionInterceptor.builder().backend(backend).toolTokenLimitBeforeEvict(1)
			.build();

		var result = interceptor.interceptToolCall(request, ignored -> original);
		assertThat(result.getResult()).contains("/archive/confirmed");
		assertThat(result.getToolCallId()).isEqualTo("call");
		assertThat(result.getMetadata()).isEqualTo(original.getMetadata());
	}

	private static ChatResponse response(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}

}
