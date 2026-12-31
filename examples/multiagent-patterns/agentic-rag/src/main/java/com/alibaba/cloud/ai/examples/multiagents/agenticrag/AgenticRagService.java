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
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Runs the agentic RAG graph for a question and exposes the final state.
 */
public class AgenticRagService {

	private final CompiledGraph graph;

	public AgenticRagService(CompiledGraph graph) {
		this.graph = graph;
	}

	/**
	 * Run the agentic RAG graph. Each invocation starts from a fresh state.
	 */
	public AgenticRagResult run(String question) throws GraphRunnerException {
		Map<String, Object> inputs = Map.of(AgenticRagState.QUESTION, question);
		Optional<OverAllState> result = graph.invoke(inputs);
		if (result.isEmpty()) {
			return new AgenticRagResult(question, "", AgenticRagState.ROUTE_RETRIEVAL, 0, List.of(), null);
		}
		OverAllState state = result.get();
		return new AgenticRagResult(
				question,
				AgenticRagState.string(state, AgenticRagState.ANSWER, ""),
				AgenticRagState.string(state, AgenticRagState.ROUTE, AgenticRagState.ROUTE_RETRIEVAL),
				AgenticRagState.integer(state, AgenticRagState.RETRIEVAL_ROUNDS, 0),
				AgenticRagState.documents(state),
				state);
	}

	public record AgenticRagResult(String question, String answer, String route, int retrievalRounds,
			List<String> documents, OverAllState state) {

		public boolean usedRetrieval() {
			return AgenticRagState.ROUTE_RETRIEVAL.equals(route);
		}

	}

}
