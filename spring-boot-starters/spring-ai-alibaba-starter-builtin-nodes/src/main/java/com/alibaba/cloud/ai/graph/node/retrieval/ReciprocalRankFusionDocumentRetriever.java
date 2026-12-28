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

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;

import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;
import org.springframework.util.Assert;

/**
 * Combines ranked results from multiple retrievers using reciprocal rank fusion.
 * Each source contributes {@code weight / (rankConstant + rank)} for the first
 * occurrence of a document ID in its list, where rank is the one-based position.
 * Equal computed scores are resolved in first encounter order.
 * <p>
 * Retrievers must use the same stable IDs for the same chunks. The first document
 * seen for each ID is returned unchanged, including its original score and metadata.
 * The fusion score is used only for ordering.
 * <p>
 * Delegates receive the original query in registration order. Exceptions propagate
 * to the caller. Concurrent calls require thread-safe delegates.
 */
public final class ReciprocalRankFusionDocumentRetriever implements DocumentRetriever {

	private static final Comparator<Hit> BEST_FIRST = Comparator.comparingDouble((Hit hit) -> hit.score)
		.reversed()
		.thenComparingInt(hit -> hit.order);

	private final List<Source> sources;

	private final int rankConstant;

	private final int topK;

	private ReciprocalRankFusionDocumentRetriever(Builder builder) {
		Assert.notEmpty(builder.sources, "At least one retriever is required");
		this.sources = List.copyOf(builder.sources);
		this.rankConstant = builder.rankConstant;
		this.topK = builder.topK;
	}

	public static Builder builder() {
		return new Builder();
	}

	@Override
	public List<Document> retrieve(Query query) {
		Assert.notNull(query, "query must not be null");
		Map<String, Hit> hits = new HashMap<>();
		for (Source source : this.sources) {
			Set<String> seen = new HashSet<>();
			int rank = 0;
			for (Document document : source.retriever().retrieve(query)) {
				rank++;
				if (seen.add(document.getId())) {
					Hit hit = hits.computeIfAbsent(document.getId(), id -> new Hit(document, hits.size()));
					hit.score += source.weight() / (this.rankConstant + (double) rank);
				}
			}
		}
		return selectTopK(hits);
	}

	private List<Document> selectTopK(Map<String, Hit> hits) {
		// Keep the worst retained hit at the head so that only the final K need sorting.
		PriorityQueue<Hit> best = new PriorityQueue<>(BEST_FIRST.reversed());
		for (Hit hit : hits.values()) {
			if (best.size() < this.topK) {
				best.add(hit);
			}
			else if (BEST_FIRST.compare(hit, best.element()) < 0) {
				best.remove();
				best.add(hit);
			}
		}
		return best.stream().sorted(BEST_FIRST).map(hit -> hit.document).toList();
	}

	private record Source(DocumentRetriever retriever, double weight) {
	}

	private static final class Hit {

		private final Document document;

		private final int order;

		private double score;

		private Hit(Document document, int order) {
			this.document = document;
			this.order = order;
		}

	}

	public static final class Builder {

		private final List<Source> sources = new ArrayList<>();

		private int rankConstant = 60;

		private int topK = 4;

		private Builder() {
		}

		/**
		 * Add a ranked source with unit weight.
		 */
		public Builder retriever(DocumentRetriever retriever) {
			return retriever(retriever, 1.0);
		}

		/**
		 * Add a ranked source with a positive, finite weight.
		 */
		public Builder retriever(DocumentRetriever retriever, double weight) {
			Assert.notNull(retriever, "retriever must not be null");
			Assert.isTrue(Double.isFinite(weight) && weight > 0, "weight must be finite and positive");
			this.sources.add(new Source(retriever, weight));
			return this;
		}

		/**
		 * Set the rank constant (default 60). Smaller values favor the first few hits.
		 */
		public Builder rankConstant(int rankConstant) {
			Assert.isTrue(rankConstant > 0, "rankConstant must be positive");
			this.rankConstant = rankConstant;
			return this;
		}

		/**
		 * Limit the number of unique documents after fusion (default 4).
		 */
		public Builder topK(int topK) {
			Assert.isTrue(topK > 0, "topK must be positive");
			this.topK = topK;
			return this;
		}

		public ReciprocalRankFusionDocumentRetriever build() {
			return new ReciprocalRankFusionDocumentRetriever(this);
		}

	}

}
