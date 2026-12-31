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
package com.alibaba.cloud.ai.graph.node;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.alibaba.cloud.ai.dashscope.rerank.DashScopeRerankOptions;
import com.alibaba.cloud.ai.document.DocumentWithScore;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.model.RerankModel;
import com.alibaba.cloud.ai.model.RerankRequest;
import com.alibaba.cloud.ai.model.RerankResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KnowledgeRetrievalNodeContractTest {

	@Test
	void writesOriginalDocumentsWithoutOverwritingTheQuestion() throws Exception {
		var document = Document.builder().id("manual:23").text("Warranty policy")
			.metadata(Map.of("source", "manual")).score(0.8).build();
		var node = KnowledgeRetrievalNode.builder()
			.inputKey("question")
			.outputKey("evidence")
			.documentRetriever(query -> {
				assertThat(query.text()).isEqualTo("What is covered?");
				return List.of(document);
			})
			.augmentPrompt(false)
			.build();

		var state = new OverAllState(Map.of("question", "What is covered?"));
		assertThat(node.apply(state)).containsExactlyEntriesOf(Map.of("evidence", List.of(document)));
		assertThat(state.value("question", String.class)).contains("What is covered?");
	}

	@Test
	void usesPostProcessedEvidenceForBothOutputAndPrompt() throws Exception {
		var obsolete = new Document("Superseded terms");
		var appendix = Document.builder().id("manual:9").text("Appendix").metadata(Map.of("page", 9)).build();
		var policy = Document.builder().id("manual:3").text("Current terms").metadata(Map.of("page", 3)).build();
		var node = KnowledgeRetrievalNode.builder()
			.inputKey("question")
			.outputKey("evidence")
			.documentRetriever(query -> List.of(obsolete, appendix, policy))
			.documentPostProcessor((query, documents) -> {
				assertThat(query.text()).isEqualTo("What is covered?");
				assertThat(documents).containsExactly(obsolete, appendix, policy);
				return List.of(documents.get(2), documents.get(1));
			})
			.build();

		var result = node.apply(new OverAllState(Map.of("question", "What is covered?")));
		assertThat(result).containsEntry("evidence", List.of(policy, appendix));
		assertThat((String) result.get("question")).startsWith("What is covered?")
			.containsSubsequence("Current terms", "Appendix")
			.doesNotContain("Superseded terms");
	}

	@Test
	void canFilterOutTheOnlyVectorSearchResult() throws Exception {
		var vectorStore = mock(VectorStore.class);
		var obsolete = new Document("Obsolete");
		when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(obsolete));
		var node = KnowledgeRetrievalNode.builder()
			.userPrompt("question")
			.vectorStore(vectorStore)
			.documentPostProcessor((query, documents) -> {
				assertThat(documents).containsExactly(obsolete);
				return List.of();
			})
			.augmentPrompt(false)
			.build();

		assertThat(node.apply(new OverAllState(Map.of()))).containsExactlyEntriesOf(Map.of("output", List.of()));
		verify(vectorStore).similaritySearch(any(SearchRequest.class));
	}

	@Test
	void skipsPostProcessingWhenRetrievalIsEmpty() throws Exception {
		var node = KnowledgeRetrievalNode.builder()
			.userPrompt("question")
			.documentRetriever(query -> List.of())
			.documentPostProcessor((query, documents) -> {
				throw new AssertionError("No documents to process");
			})
			.build();

		assertThat(node.apply(new OverAllState(Map.of()))).containsEntry("user_prompt", "question")
			.containsEntry("output", List.of());
	}

	@Test
	void propagatesPostProcessorFailureInsteadOfReturningUnfilteredEvidence() {
		var failure = new IllegalStateException("filter unavailable");
		var node = KnowledgeRetrievalNode.builder()
			.userPrompt("question")
			.documentRetriever(query -> List.of(new Document("first"), new Document("second")))
			.documentPostProcessor((query, documents) -> {
				throw failure;
			})
			.build();

		assertThatThrownBy(() -> node.apply(new OverAllState(Map.of()))).isSameAs(failure);
	}

	@Test
	void rejectsAmbiguousPostProcessingConfiguration() {
		DocumentPostProcessor processor = (query, documents) -> documents;
		assertThatThrownBy(() -> KnowledgeRetrievalNode.builder().documentPostProcessor(null))
			.isInstanceOf(IllegalArgumentException.class);
		for (var builder : List.of(KnowledgeRetrievalNode.builder().enableRanker(true),
				KnowledgeRetrievalNode.builder().enableRankerKey("rank"),
				KnowledgeRetrievalNode.builder().rerankModel(mock(RerankModel.class)),
				KnowledgeRetrievalNode.builder().rerankModelKey("model"),
				KnowledgeRetrievalNode.builder().rerankOptions(DashScopeRerankOptions.builder().build()),
				KnowledgeRetrievalNode.builder().rerankOptionsKey("options"))) {
			assertThatThrownBy(() -> builder.documentPostProcessor(processor).build())
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("documentPostProcessor");
		}
	}

	@Test
	void rerankPostProcessorRetainsOriginalEvidenceInTheModelRankedOrder() throws Exception {
		var first = Document.builder().id("manual:1").text("Warranty").metadata(Map.of("page", 1)).build();
		var second = Document.builder().id("manual:2").text("Returns").metadata(Map.of("page", 2)).build();
		var documents = List.of(first, second);
		var query = new Query("Returns");
		var options = DashScopeRerankOptions.builder().topN(2).build();
		var model = mock(RerankModel.class);
		when(model.call(any(RerankRequest.class))).thenAnswer(invocation -> {
			RerankRequest request = invocation.getArgument(0);
			assertThat(request.getQuery()).isEqualTo(query.text());
			assertThat(request.getInstructions()).containsExactly(first, second);
			assertThat(request.getOptions()).isSameAs(options);
			return new RerankResponse(List.of(
					rankedDocument("manual:2", 0.9), rankedDocument("manual:1", 0.3)));
		});

		DocumentPostProcessor ranker = new KnowledgeRetrievalNode.KnowledgeRetrievalDocumentRanker(model, options);
		var ranked = ranker.process(query, documents);
		assertThat(ranked).containsExactly(second, first);
		assertThat(ranker.apply(query, documents)).containsExactly(second, first);
		var composed = ranker.andThen(List::copyOf).apply(query, documents);
		assertThat(composed).containsExactly(second, first);
		assertThat(composed.get(0)).isSameAs(second);
		assertThat(composed.get(1)).isSameAs(first);
		assertThat(composed.get(0).getMetadata()).containsEntry("page", 2);

		var node = KnowledgeRetrievalNode.builder()
			.inputKey("question")
			.outputKey("evidence")
			.documentRetriever(ignored -> documents)
			.enableRanker(true)
			.rerankModel(model)
			.rerankOptions(options)
			.augmentPrompt(false)
			.build();
		assertThat(node.apply(new OverAllState(Map.of("question", query.text()))))
			.containsExactlyEntriesOf(Map.of("evidence", ranked));
		verify(model, times(4)).call(any(RerankRequest.class));
	}

	@Test
	void rerankPostProcessorApplyPreservesEvidenceOnModelFailure() throws Exception {
		var documents = List.of(new Document("Warranty"), new Document("Returns"));
		var query = new Query("Returns");
		var model = mock(RerankModel.class);
		when(model.call(any(RerankRequest.class))).thenThrow(new IllegalStateException("reranker unavailable"));
		DocumentPostProcessor ranker = new KnowledgeRetrievalNode.KnowledgeRetrievalDocumentRanker(model,
				DashScopeRerankOptions.builder().build());

		assertThat(ranker.process(query, documents)).isSameAs(documents);
		assertThat(ranker.apply(query, documents)).isSameAs(documents);
		assertThat(retrievalNode(model, documents).apply(new OverAllState())).containsEntry("output", documents);
		verify(model, times(3)).call(any(RerankRequest.class));
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void rerankCancellationStopsRetrievalAndDownstreamExecution(boolean wrapped) throws Exception {
		var documents = List.of(new Document("Warranty"), new Document("Returns"));
		var query = new Query("Returns");
		var cancellation = new CancellationException("stopped");
		var model = mock(RerankModel.class);
		when(model.call(any(RerankRequest.class)))
			.thenThrow(wrapped ? new CompletionException(cancellation) : cancellation);
		DocumentPostProcessor ranker = new KnowledgeRetrievalNode.KnowledgeRetrievalDocumentRanker(model,
				DashScopeRerankOptions.builder().build());
		var node = retrievalNode(model, documents);

		assertThatThrownBy(() -> ranker.process(query, documents)).isSameAs(cancellation);
		assertThatThrownBy(() -> ranker.apply(query, documents)).isSameAs(cancellation);
		assertThatThrownBy(() -> node.apply(new OverAllState())).isSameAs(cancellation);

		var answers = new AtomicInteger();
		var graph = new StateGraph().addNode("retrieve", node_async(node))
			.addNode("answer", node_async(state -> {
				answers.incrementAndGet();
				return Map.of();
			}))
			.addEdge(START, "retrieve")
			.addEdge("retrieve", "answer")
			.addEdge("answer", END)
			.compile();
		assertThatThrownBy(() -> graph.invoke(Map.of())).isSameAs(cancellation);
		assertThat(answers).hasValue(0);
	}

	private static KnowledgeRetrievalNode retrievalNode(RerankModel model, List<Document> documents) {
		return KnowledgeRetrievalNode.builder()
			.userPrompt("Returns")
			.documentRetriever(query -> documents)
			.enableRanker(true)
			.rerankModel(model)
			.rerankOptions(DashScopeRerankOptions.builder().build())
			.build();
	}

	private static DocumentWithScore rankedDocument(String id, double score) {
		var ranked = new DocumentWithScore();
		ranked.setDocument(Document.builder().id(id).text("Reranker output").build());
		ranked.setScore(score);
		return ranked;
	}

	@Test
	void rejectsAFilterThatTheSuppliedRetrieverWouldIgnore() {
		var filter = new FilterExpressionBuilder().eq("tenant", "a").build();
		assertThatThrownBy(() -> KnowledgeRetrievalNode.builder()
			.documentRetriever(query -> List.of())
			.filterExpression(filter)
			.build()).isInstanceOf(IllegalStateException.class).hasMessageContaining("documentRetriever");
		assertThatThrownBy(() -> KnowledgeRetrievalNode.builder()
			.documentRetriever(query -> List.of())
			.inputKey("question")
			.outputKey("question")
			.augmentPrompt(false)
			.build()).isInstanceOf(IllegalStateException.class).hasMessageContaining("keys must differ");
	}

	@Test
	void keepsLegacyPromptOutputAndVectorSearchOptions() throws Exception {
		var document = new Document("answer");
		var vectorStore = mock(VectorStore.class);
		var filter = new FilterExpressionBuilder().eq("tenant", "a").build();
		when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(invocation -> {
			SearchRequest request = invocation.getArgument(0);
			assertThat(request.getQuery()).isEqualTo("question");
			assertThat(request.getTopK()).isEqualTo(2);
			assertThat(request.getSimilarityThreshold()).isEqualTo(0.5);
			assertThat(request.getFilterExpression()).isEqualTo(filter);
			return List.of(document);
		});
		var node = KnowledgeRetrievalNode.builder()
			.inputKey("question")
			.topK(5)
			.topKKey("top_k")
			.similarityThreshold(0.5)
			.filterExpressionKey("filter")
			.vectorStore(vectorStore)
			.build();

		assertThat(node.apply(new OverAllState(Map.of("question", "question", "top_k", 2, "filter", filter))))
			.containsEntry("question", "questionDocument: \n\nanswer\n")
			.containsEntry("output", List.of(document));
	}

	@Test
	void isolatesConcurrentAndFailedInvocations() throws Exception {
		var vectorStore = mock(VectorStore.class);
		var firstSearch = new CountDownLatch(1);
		var releaseFirstSearch = new CountDownLatch(1);
		var tenantA = new FilterExpressionBuilder().eq("tenant", "a").build();
		var tenantB = new FilterExpressionBuilder().eq("tenant", "b").build();
		var failure = new IllegalStateException("retriever unavailable");
		when(vectorStore.similaritySearch(any(SearchRequest.class))).thenAnswer(invocation -> {
			SearchRequest request = invocation.getArgument(0);
			return switch (request.getQuery()) {
				case "first" -> {
					assertThat(request.getFilterExpression()).isEqualTo(tenantA);
					firstSearch.countDown();
					assertThat(releaseFirstSearch.await(5, TimeUnit.SECONDS)).isTrue();
					yield List.of(new Document("first result"));
				}
				case "second" -> {
					assertThat(request.getFilterExpression()).isEqualTo(tenantB);
					throw failure;
				}
				case "default" -> {
					assertThat(request.getFilterExpression()).isNull();
					yield List.of();
				}
				default -> throw new AssertionError("Unexpected query " + request.getQuery());
			};
		});
		var node = KnowledgeRetrievalNode.builder()
			.inputKey("question")
			.userPrompt("default")
			.filterExpressionKey("filter")
			.vectorStore(vectorStore)
			.build();
		var executor = Executors.newSingleThreadExecutor();
		try {
			var first = executor.submit(() -> node.apply(new OverAllState(Map.of("question", "first", "filter", tenantA))));
			assertThat(firstSearch.await(5, TimeUnit.SECONDS)).isTrue();
			assertThatThrownBy(() -> node.apply(new OverAllState(Map.of("question", "second", "filter", tenantB))))
				.isSameAs(failure);
			releaseFirstSearch.countDown();
			assertThat(first.get(5, TimeUnit.SECONDS)).containsEntry("question", "firstDocument: \n\nfirst result\n");
			assertThat(node.apply(new OverAllState(Map.of())))
				.containsEntry("question", "default")
				.containsEntry("output", List.of());
		}
		finally {
			releaseFirstSearch.countDown();
			executor.shutdownNow();
		}
	}

}
