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
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * LLM quality gate for retrieval-based answers.
 *
 * <p>Checks whether the answer is complete and supported by the retrieved documents.
 * When it is not, the gate proposes a refined query and the graph retrieves again,
 * bounded by {@code maxRetries}. Unparseable output defaults to completion so the
 * graph cannot loop unexpectedly.</p>
 */
public class CheckNode implements NodeAction {

	public static final int DEFAULT_MAX_RETRIES = 2;

	private static final String CHECK_PROMPT = """
			You are a quality gate for a product support answer.
			Review the question, the retrieved documentation, and the draft answer.
			Decide whether the answer is complete and supported by the documentation.

			If it is complete, respond exactly:
			STATUS: PASS

			If important information is missing or the answer is incomplete, propose a better \
			search query for the missing information and respond exactly:
			STATUS: RETRY
			QUERY: <refined search query>

			Question: %s

			Retrieved documentation:
			%s

			Draft answer:
			%s
			""";

	private final ChatModel chatModel;

	private final int maxRetries;

	public CheckNode(ChatModel chatModel) {
		this(chatModel, DEFAULT_MAX_RETRIES);
	}

	public CheckNode(ChatModel chatModel, int maxRetries) {
		this.chatModel = chatModel;
		this.maxRetries = maxRetries;
	}

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {
		String question = AgenticRagState.string(state, AgenticRagState.QUESTION, "");
		String answer = AgenticRagState.string(state, AgenticRagState.ANSWER, "");
		String currentQuery = AgenticRagState.string(state, AgenticRagState.QUERY, question);
		int rounds = AgenticRagState.integer(state, AgenticRagState.RETRIEVAL_ROUNDS, 0);
		List<String> documents = AgenticRagState.documents(state);
		String context = documents.isEmpty() ? "(no documents retrieved)" : String.join("\n", documents);

		String output = chatModel.call(new Prompt(CHECK_PROMPT.formatted(question, context, answer)))
				.getResult()
				.getOutput()
				.getText();
		CheckResult result = parse(output, currentQuery);

		// Allow retries while rounds <= maxRetries, i.e. up to maxRetries + 1 retrieval rounds.
		boolean exhausted = rounds > maxRetries;
		boolean retry = AgenticRagState.DECISION_RETRY.equals(result.decision()) && !exhausted;
		return Map.of(
				AgenticRagState.CHECK_DECISION, retry ? AgenticRagState.DECISION_RETRY : AgenticRagState.DECISION_DONE,
				AgenticRagState.QUERY, retry ? result.query() : currentQuery);
	}

	static CheckResult parse(String output, String fallbackQuery) {
		if (output == null || output.isBlank()) {
			return new CheckResult(AgenticRagState.DECISION_DONE, fallbackQuery);
		}
		String status = null;
		String query = null;
		String firstLine = null;
		for (String line : output.split("\\R")) {
			String trimmed = line.trim();
			if (trimmed.isEmpty()) {
				continue;
			}
			if (firstLine == null) {
				firstLine = trimmed;
			}
			String upper = trimmed.toUpperCase(Locale.ROOT);
			if (upper.startsWith("STATUS:")) {
				status = trimmed.substring("STATUS:".length()).trim();
			}
			else if (upper.startsWith("QUERY:")) {
				query = trimmed.substring("QUERY:".length()).trim();
			}
		}
		String decisionSource = status != null ? status : firstLine;
		boolean retry = decisionSource != null
				&& decisionSource.toUpperCase(Locale.ROOT).contains("RETRY");
		if (!retry) {
			return new CheckResult(AgenticRagState.DECISION_DONE, fallbackQuery);
		}
		if (query == null || query.isBlank()) {
			query = fallbackQuery;
		}
		return new CheckResult(AgenticRagState.DECISION_RETRY, query);
	}

	record CheckResult(String decision, String query) {
	}

}
