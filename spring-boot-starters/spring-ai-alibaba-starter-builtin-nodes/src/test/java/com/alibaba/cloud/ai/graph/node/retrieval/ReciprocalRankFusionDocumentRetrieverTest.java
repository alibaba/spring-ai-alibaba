/*
 * Copyright 2025-2026 the original author or authors.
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
package com.alibaba.cloud.ai.graph.node.retrieval;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.node.KnowledgeRetrievalNode;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReciprocalRankFusionDocumentRetrieverTest {

	private static final Query QUERY = new Query("How do I reset the printer?");

	private static Document chunk(String id) {
		return Document.builder().id(id).text("Passage " + id).build();
	}

	@Test
	void fusesBeforeLimitingAndPreservesTheFirstDocumentForCitations() throws Exception {
		Document evidence = Document.builder().id("manual:2").text("Press reset").score(0.32)
			.metadata(Map.of("page", 2)).build();
		Document otherCopy = Document.builder().id("manual:2").text("Another copy").score(9.5).build();
		var retriever = ReciprocalRankFusionDocumentRetriever.builder()
			.retriever(query -> List.of(chunk("manual:1"), evidence))
			.retriever(query -> List.of(chunk("manual:3"), otherCopy))
			.topK(1)
			.build();
		var node = KnowledgeRetrievalNode.builder().inputKey("question").outputKey("evidence")
			.documentRetriever(retriever).augmentPrompt(false).build();

		var state = new OverAllState(Map.of("question", QUERY.text()));
		var result = node.apply(state);

		assertThat(result).containsOnlyKeys("evidence");
		assertThat((List<?>) result.get("evidence")).singleElement().isSameAs(evidence);
		assertThat(evidence.getScore()).isEqualTo(0.32);
		assertThat(evidence.getMetadata()).containsEntry("page", 2);
		assertThat(state.value("question", String.class)).contains(QUERY.text());
	}

	@Test
	void countsOnlyTheFirstOccurrencePerSourceAndUsesOriginalRanks() {
		var retriever = ReciprocalRankFusionDocumentRetriever.builder()
			.retriever(query -> List.of(chunk("a"), chunk("a"), chunk("b"), chunk("d")))
			.retriever(query -> List.of(chunk("c"), chunk("b"), chunk("e")))
			.build();

		// The second a earns no vote, but still occupies a position: e (3) must beat d (4).
		assertThat(retriever.retrieve(QUERY)).extracting(Document::getId).containsExactly("b", "a", "c", "e");
	}

	@Test
	void resolvesTiesInEncounterOrderEvenAtTheTopKBoundary() {
		var retriever = ReciprocalRankFusionDocumentRetriever.builder()
			.retriever(query -> List.of(chunk("z"), chunk("a")))
			.retriever(query -> List.of(chunk("a"), chunk("z")))
			.topK(1)
			.build();

		assertThat(retriever.apply(QUERY)).extracting(Document::getId).containsExactly("z");
	}

	@Test
	void honorsSourceWeightsAndRankConstant() {
		DocumentRetriever lexical = query -> List.of(chunk("a"), chunk("b"), chunk("c"), chunk("shared"));
		DocumentRetriever vector = query -> List.of(chunk("d"), chunk("e"), chunk("f"), chunk("shared"));
		var builder = ReciprocalRankFusionDocumentRetriever.builder().retriever(lexical).retriever(vector);
		var standard = builder.build();
		var steep = builder.rankConstant(1).topK(2).build();
		var weighted = ReciprocalRankFusionDocumentRetriever.builder().retriever(lexical)
			.retriever(vector, 2).rankConstant(1).topK(1).build();

		assertThat(standard.retrieve(QUERY)).extracting(Document::getId).containsExactly("shared", "a", "d", "b");
		assertThat(steep.retrieve(QUERY)).extracting(Document::getId).containsExactly("a", "d");
		assertThat(weighted.retrieve(QUERY)).extracting(Document::getId).containsExactly("d");
	}

	@Test
	void passesTheOriginalQueryAndToleratesEmptyRankings() {
		var builder = ReciprocalRankFusionDocumentRetriever.builder().retriever(query -> {
			assertThat(query).isSameAs(QUERY);
			return List.of();
		});
		var empty = builder.build();
		var withHits = builder.retriever(query -> {
			assertThat(query).isSameAs(QUERY);
			return List.of(chunk("b"));
		}).topK(Integer.MAX_VALUE).build();

		assertThat(empty.retrieve(QUERY)).isEmpty();
		assertThat(withHits.retrieve(QUERY)).extracting(Document::getId).containsExactly("b");
	}

	@Test
	void propagatesFailureInsteadOfReturningPartialResults() {
		var failure = new IllegalStateException("vector index unavailable");
		var retriever = ReciprocalRankFusionDocumentRetriever.builder()
			.retriever(query -> List.of(chunk("a")))
			.retriever(query -> {
				throw failure;
			}).build();

		assertThatThrownBy(() -> retriever.retrieve(QUERY)).isSameAs(failure);
	}

	@Test
	void isolatesOverlappingQueries() throws Exception {
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var retriever = ReciprocalRankFusionDocumentRetriever.builder()
			.retriever(query -> List.of(chunk(query.text())))
			.retriever(query -> {
				if ("first".equals(query.text())) {
					entered.countDown();
					try {
						assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
					}
					catch (InterruptedException ex) {
						Thread.currentThread().interrupt();
						throw new IllegalStateException(ex);
					}
				}
				return List.of(chunk("shared"));
			}).build();

		var executor = Executors.newSingleThreadExecutor();
		try {
			var first = executor.submit(() -> retriever.retrieve(new Query("first")));
			assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
			assertThat(retriever.retrieve(new Query("second"))).extracting(Document::getId)
				.containsExactly("second", "shared");
			release.countDown();
			assertThat(first.get(5, TimeUnit.SECONDS)).extracting(Document::getId).containsExactly("first", "shared");
		}
		finally {
			release.countDown();
			executor.shutdownNow();
		}
	}

	@Test
	void rejectsInvalidConfiguration() {
		var builder = ReciprocalRankFusionDocumentRetriever.builder();
		assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> builder.retriever(null)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> builder.rankConstant(0)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> builder.topK(-1)).isInstanceOf(IllegalArgumentException.class);
		for (double weight : new double[] { 0, -1, Double.NaN, Double.POSITIVE_INFINITY }) {
			assertThatThrownBy(() -> builder.retriever(query -> List.of(), weight))
				.isInstanceOf(IllegalArgumentException.class);
		}
	}

}
