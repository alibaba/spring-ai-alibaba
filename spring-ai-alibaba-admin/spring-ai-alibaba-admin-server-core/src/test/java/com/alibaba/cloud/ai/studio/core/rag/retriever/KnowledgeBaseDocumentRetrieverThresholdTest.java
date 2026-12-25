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

package com.alibaba.cloud.ai.studio.core.rag.retriever;

import java.util.List;

import com.alibaba.cloud.ai.studio.core.rag.vectorstore.VectorStoreFactory;
import com.alibaba.cloud.ai.studio.core.rag.vectorstore.VectorStoreService;
import com.alibaba.cloud.ai.studio.runtime.domain.app.FileSearchOptions;
import com.alibaba.cloud.ai.studio.runtime.domain.knowledgebase.IndexConfig;
import com.alibaba.cloud.ai.studio.runtime.domain.knowledgebase.KnowledgeBase;
import org.junit.jupiter.api.Test;

import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class KnowledgeBaseDocumentRetrieverThresholdTest {

	@Test
	void shouldKeepDocumentsAtTheSimilarityThreshold() {
		assertThat(retrieve(0.5f, null)).extracting(Document::getScore).containsExactly(1.0, 0.5);
	}

	@Test
	void shouldKeepExactMatchesAtTheMaximumThreshold() {
		assertThat(retrieve(1.0f, null)).extracting(Document::getScore).containsExactly(1.0);
	}

	@Test
	void shouldApplyTopKWithoutASimilarityThreshold() {
		assertThat(retrieve(null, 2)).extracting(Document::getScore).containsExactly(1.0, 0.5);
	}

	private List<Document> retrieve(Float threshold, Integer topK) {
		KnowledgeBase knowledgeBase = new KnowledgeBase();
		knowledgeBase.setWorkspaceId("workspace");
		knowledgeBase.setIndexConfig(new IndexConfig());
		knowledgeBase.setSearchConfig(FileSearchOptions.builder().searchType("semantic").build());

		VectorStoreFactory factory = mock(VectorStoreFactory.class);
		VectorStoreService service = mock(VectorStoreService.class);
		VectorStore store = mock(VectorStore.class);
		when(factory.getVectorStoreService()).thenReturn(service);
		when(service.getVectorStore(knowledgeBase.getIndexConfig())).thenReturn(store);
		when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(
				Document.builder().text("Below threshold").score(0.49).build(),
				Document.builder().text("At threshold").score(0.5).build(),
				Document.builder().text("Exact match").score(1.0).build(), new Document("Unscored")));

		FileSearchOptions options = FileSearchOptions.builder().similarityThreshold(threshold).topK(topK).build();
		return new KnowledgeBaseDocumentRetriever(List.of(knowledgeBase), factory, null, options)
			.retrieve(new Query("test"));
	}

}
