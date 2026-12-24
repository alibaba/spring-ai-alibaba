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

import com.alibaba.cloud.ai.graph.OverAllState;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * State keys and route values shared by the agentic RAG graph nodes.
 */
public final class AgenticRagState {

	/** The original user question. */
	public static final String QUESTION = "question";

	/** The current retrieval query, initially the question and then refined by the quality gate. */
	public static final String QUERY = "query";

	/** Routing decision: {@link #ROUTE_RETRIEVAL} or {@link #ROUTE_DIRECT}. */
	public static final String ROUTE = "route";

	/** The classifier determined the question needs knowledge base retrieval. */
	public static final String ROUTE_RETRIEVAL = "retrieval";

	/** The classifier determined the question is conversational and needs no retrieval. */
	public static final String ROUTE_DIRECT = "direct";

	/** Documents accumulated across retrieval rounds (append with deduplication). */
	public static final String DOCUMENTS = "documents";

	/** The generated answer. */
	public static final String ANSWER = "answer";

	/** Number of completed retrieval rounds. */
	public static final String RETRIEVAL_ROUNDS = "retrieval_rounds";

	/** Quality gate decision: {@link #DECISION_RETRY} or {@link #DECISION_DONE}. */
	public static final String CHECK_DECISION = "check_decision";

	/** The answer is complete or the retry budget is exhausted. */
	public static final String DECISION_DONE = "done";

	/** The answer is incomplete; retrieve again with the refined query. */
	public static final String DECISION_RETRY = "retry";

	private AgenticRagState() {
	}

	public static String string(OverAllState state, String key, String defaultValue) {
		return state.value(key).map(String::valueOf).orElse(defaultValue);
	}

	public static int integer(OverAllState state, String key, int defaultValue) {
		return state.value(key)
				.map(value -> value instanceof Number number ? number.intValue() : Integer.parseInt(value.toString()))
				.orElse(defaultValue);
	}

	public static List<String> documents(OverAllState state) {
		Object raw = state.value(DOCUMENTS).orElse(null);
		List<String> documents = new ArrayList<>();
		if (raw instanceof Collection<?> collection) {
			for (Object item : collection) {
				if (item != null) {
					documents.add(String.valueOf(item));
				}
			}
		}
		else if (raw != null) {
			documents.add(String.valueOf(raw));
		}
		return documents;
	}

}
