/*
 * Copyright 2026 the original author or authors.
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

package org.springframework.ai.vectorstore.elasticsearch;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ElasticsearchHybridSearchTest {

	private final ElasticsearchVectorStore store = mock(ElasticsearchVectorStore.class);

	private final Document match = new Document("matched text");

	@BeforeEach
	void setUp() {
		when(this.store.searchByHybrid(any())).thenCallRealMethod();
	}

	@ParameterizedTest
	@ValueSource(floats = { 0.0f, 0.1f })
	void skipsSemanticSearchWhenItsShareRoundsToZero(float weight) {
		var filter = new FilterExpressionBuilder().eq("enabled", true).build();
		SearchRequest request = SearchRequest.builder()
			.query("test")
			.topK(3)
			.hybridWeight(weight)
			.similarityThreshold(0.25)
			.filterExpression(filter)
			.build();
		when(this.store.searchByFullText(any())).thenReturn(List.of(this.match));

		assertThat(this.store.searchByHybrid(request)).containsExactly(this.match);
		verify(this.store, never()).searchBySemantic(any());
		verify(this.store).searchByFullText(argThat(r -> r.getTopK() == 3 && r.getQuery().equals("test")
				&& r.getSimilarityThreshold() == 0.25 && filter.equals(r.getFilterExpression())));
	}

	@ParameterizedTest
	@ValueSource(floats = { 0.9f, 1.0f })
	void skipsFullTextSearchWhenItsShareRoundsToZero(float weight) {
		SearchRequest request = SearchRequest.builder().query("test").topK(3).hybridWeight(weight).build();
		when(this.store.searchBySemantic(any())).thenReturn(List.of(this.match));

		assertThat(this.store.searchByHybrid(request)).containsExactly(this.match);
		verify(this.store, never()).searchByFullText(any());
		verify(this.store).searchBySemantic(argThat(r -> r.getTopK() == 3));
	}

	@Test
	void mergesOverlappingResultsWhenBothBranchesHaveHits() {
		SearchRequest request = SearchRequest.builder().query("test").topK(3).hybridWeight(0.7f).build();
		Document other = new Document("another match");
		when(this.store.searchByFullText(any())).thenReturn(List.of(this.match));
		when(this.store.searchBySemantic(any())).thenReturn(List.of(this.match, other));

		assertThat(this.store.searchByHybrid(request)).containsExactlyInAnyOrder(this.match, other);
		verify(this.store).searchByFullText(argThat(r -> r.getTopK() == 1));
		verify(this.store).searchBySemantic(argThat(r -> r.getTopK() == 2));
	}

}
