/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.examples.multiagents.agenticrag;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgenticRagGraphTest {

	private static final String ROUTER_MARKER = "You are a router";

	private static final String GATE_MARKER = "You are a quality gate";

	@Test
	void conversationalQuestionSkipsRetrievalAndQualityGate() throws Exception {
		VectorStore vectorStore = mock(VectorStore.class);
		AtomicInteger modelCalls = new AtomicInteger();
		ChatModel chatModel = prompt -> {
			modelCalls.incrementAndGet();
			String text = promptText(prompt);
			if (text.contains(ROUTER_MARKER)) {
				return response("DIRECT");
			}
			return response("Hello! How can I help?");
		};

		AgenticRagService.AgenticRagResult result = service(chatModel, vectorStore, 2)
				.run("Hi! Thanks for your help.");

		assertThat(result.route()).isEqualTo(AgenticRagState.ROUTE_DIRECT);
		assertThat(result.usedRetrieval()).isFalse();
		assertThat(result.retrievalRounds()).isZero();
		assertThat(result.answer()).isEqualTo("Hello! How can I help?");
		assertThat(result.documents()).isEmpty();
		assertThat(modelCalls).hasValue(2); // classify + direct answer, no check
		verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));
	}

	@Test
	void qualityGateRetriesRetrievalWithRefinedQueryAndKeepsEarlierDocuments() throws Exception {
		VectorStore vectorStore = mock(VectorStore.class);
		List<Document> firstRound = List.of(new Document("Starter costs $19 per month.", Map.of()));
		List<Document> secondRound = List.of(new Document("Pro includes SSO and audit logs.", Map.of()));
		when(vectorStore.similaritySearch(any(SearchRequest.class)))
				.thenReturn(firstRound, secondRound);

		AtomicInteger gateCalls = new AtomicInteger();
		ChatModel chatModel = prompt -> {
			String text = promptText(prompt);
			if (text.contains(ROUTER_MARKER)) {
				return response("RETRIEVE");
			}
			if (text.contains(GATE_MARKER)) {
				if (gateCalls.getAndIncrement() == 0) {
					return response("STATUS: RETRY\nQUERY: Pro plan SSO audit logs");
				}
				return response("STATUS: PASS");
			}
			return response("Starter is $19 and Pro includes SSO.");
		};

		AgenticRagService.AgenticRagResult result = service(chatModel, vectorStore, 2)
				.run("Compare Starter and Pro plans.");

		assertThat(result.route()).isEqualTo(AgenticRagState.ROUTE_RETRIEVAL);
		assertThat(result.retrievalRounds()).isEqualTo(2);
		assertThat(result.documents()).containsExactly(
				"Starter costs $19 per month.", "Pro includes SSO and audit logs.");
		assertThat(result.answer()).isEqualTo("Starter is $19 and Pro includes SSO.");

		ArgumentCaptor<SearchRequest> requests = ArgumentCaptor.forClass(SearchRequest.class);
		verify(vectorStore, org.mockito.Mockito.times(2)).similaritySearch(requests.capture());
		assertThat(requests.getAllValues().get(0).getQuery()).isEqualTo("Compare Starter and Pro plans.");
		assertThat(requests.getAllValues().get(1).getQuery()).isEqualTo("Pro plan SSO audit logs");
	}

	@Test
	void retriesAreBoundedByMaxRetries() throws Exception {
		VectorStore vectorStore = mock(VectorStore.class);
		when(vectorStore.similaritySearch(any(SearchRequest.class)))
				.thenReturn(List.of(new Document("Some documentation.", Map.of())))
				.thenReturn(List.of(new Document("More documentation.", Map.of())))
				.thenReturn(List.of(new Document("Even more documentation.", Map.of())))
				.thenReturn(List.of(new Document("Should never be retrieved.", Map.of())));

		AtomicInteger answerCalls = new AtomicInteger();
		AtomicInteger gateCalls = new AtomicInteger();
		ChatModel chatModel = prompt -> {
			String text = promptText(prompt);
			if (text.contains(ROUTER_MARKER)) {
				return response("RETRIEVE");
			}
			if (text.contains(GATE_MARKER)) {
				gateCalls.incrementAndGet();
				return response("STATUS: RETRY\nQUERY: another query");
			}
			answerCalls.incrementAndGet();
			return response("Partial answer.");
		};

		AgenticRagService.AgenticRagResult result = service(chatModel, vectorStore, 2)
				.run("A question that keeps failing the gate.");

		assertThat(result.retrievalRounds()).isEqualTo(3); // maxRetries + 1 rounds
		assertThat(answerCalls).hasValue(3);
		assertThat(gateCalls).hasValue(3);
		verify(vectorStore, org.mockito.Mockito.times(3)).similaritySearch(any(SearchRequest.class));
	}

	@Test
	void unparseableClassifierOutputRoutesToRetrieval() throws Exception {
		VectorStore vectorStore = mock(VectorStore.class);
		when(vectorStore.similaritySearch(any(SearchRequest.class)))
				.thenReturn(List.of(new Document("Acme Cloud documentation.", Map.of())));
		ChatModel chatModel = prompt -> {
			String text = promptText(prompt);
			if (text.contains(ROUTER_MARKER)) {
				return response("This product question cannot be answered directly.");
			}
			if (text.contains(GATE_MARKER)) {
				return response("STATUS: PASS");
			}
			return response("Here is the grounded answer.");
		};

		AgenticRagService.AgenticRagResult result = service(chatModel, vectorStore, 2)
				.run("Does Acme Cloud offer on-premise GPU clusters?");

		assertThat(result.route()).isEqualTo(AgenticRagState.ROUTE_RETRIEVAL);
		assertThat(result.retrievalRounds()).isEqualTo(1);
		assertThat(result.documents()).containsExactly("Acme Cloud documentation.");
	}

	@Test
	void eachRunStartsWithFreshState() throws Exception {
		VectorStore vectorStore = mock(VectorStore.class);
		when(vectorStore.similaritySearch(any(SearchRequest.class)))
				.thenReturn(List.of(new Document("Doc one.", Map.of())))
				.thenReturn(List.of(new Document("Doc two.", Map.of())));
		ChatModel chatModel = prompt -> {
			String text = promptText(prompt);
			if (text.contains(ROUTER_MARKER)) {
				return response("RETRIEVE");
			}
			if (text.contains(GATE_MARKER)) {
				return response("STATUS: PASS");
			}
			return response("Answer.");
		};
		AgenticRagService service = service(chatModel, vectorStore, 2);

		AgenticRagService.AgenticRagResult first = service.run("First question");
		AgenticRagService.AgenticRagResult second = service.run("Second question");

		assertThat(first.documents()).containsExactly("Doc one.");
		assertThat(second.documents()).containsExactly("Doc two.");
		assertThat(second.retrievalRounds()).isEqualTo(1);
	}

	private static AgenticRagService service(ChatModel chatModel, VectorStore vectorStore, int maxRetries)
			throws Exception {
		CompiledGraph graph = new AgenticRagConfig().agenticRagGraph(chatModel, vectorStore, maxRetries, 5);
		return new AgenticRagService(graph);
	}

	private static ChatResponse response(String text) {
		return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
	}

	private static String promptText(Prompt prompt) {
		List<String> parts = new ArrayList<>();
		for (Message message : prompt.getInstructions()) {
			if (message.getText() != null) {
				parts.add(message.getText());
			}
		}
		return String.join("\n", parts);
	}

}
