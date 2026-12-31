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
package com.alibaba.cloud.ai.examples.multiagents.agenticrag.node;

import com.alibaba.cloud.ai.examples.multiagents.agenticrag.AgenticRagState;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic vector similarity search for the current query.
 *
 * <p>Documents are returned as a list so that the graph's append-with-deduplication
 * state strategy keeps documents from earlier rounds when the quality gate retries
 * with a refined query.</p>
 */
public class RetrieveNode implements NodeAction {

	public static final int DEFAULT_TOP_K = 5;

	private final VectorStore vectorStore;

	private final int topK;

	public RetrieveNode(VectorStore vectorStore) {
		this(vectorStore, DEFAULT_TOP_K);
	}

	public RetrieveNode(VectorStore vectorStore, int topK) {
		this.vectorStore = vectorStore;
		this.topK = topK;
	}

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {
		String query = AgenticRagState.string(state, AgenticRagState.QUERY,
				AgenticRagState.string(state, AgenticRagState.QUESTION, ""));
		String question = AgenticRagState.string(state, AgenticRagState.QUESTION, "");
		List<Document> documents = vectorStore.similaritySearch(
				SearchRequest.builder().query(query.isBlank() ? question : query).topK(topK).build());
		List<String> contents = documents == null ? List.of()
				: documents.stream()
						.map(Document::getText)
						.filter(Objects::nonNull)
						.toList();
		int rounds = AgenticRagState.integer(state, AgenticRagState.RETRIEVAL_ROUNDS, 0) + 1;
		return Map.of(
				AgenticRagState.DOCUMENTS, contents,
				AgenticRagState.RETRIEVAL_ROUNDS, rounds);
	}

}
