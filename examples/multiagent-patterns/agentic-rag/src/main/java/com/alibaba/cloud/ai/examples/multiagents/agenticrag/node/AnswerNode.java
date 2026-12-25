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
import java.util.Map;

/**
 * Generates the answer. The prompt depends on the routing decision:
 * conversational questions use an unconstrained reply prompt, while retrieval
 * questions use a prompt grounded strictly in the retrieved documents.
 */
public class AnswerNode implements NodeAction {

	private static final String GROUNDED_PROMPT = """
			You are a helpful product support assistant.
			Answer the question using ONLY the product documentation provided below.
			If the documentation does not contain enough information to answer, say that you \
			could not find that information in the product documentation. Do not invent facts.

			Product documentation:
			%s

			Question: %s
			""";

	private static final String DIRECT_PROMPT = """
			You are a helpful product support assistant.
			This message is conversational and does not require a knowledge base lookup.
			Reply naturally and briefly.

			Question: %s
			""";

	private final ChatModel chatModel;

	public AnswerNode(ChatModel chatModel) {
		this.chatModel = chatModel;
	}

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {
		String question = AgenticRagState.string(state, AgenticRagState.QUESTION, "");
		String route = AgenticRagState.string(state, AgenticRagState.ROUTE,
				AgenticRagState.ROUTE_RETRIEVAL);
		String prompt;
		if (AgenticRagState.ROUTE_DIRECT.equals(route)) {
			prompt = DIRECT_PROMPT.formatted(question);
		}
		else {
			List<String> documents = AgenticRagState.documents(state);
			String context = documents.isEmpty() ? "(no documents retrieved)"
					: formatDocuments(documents);
			prompt = GROUNDED_PROMPT.formatted(context, question);
		}
		String answer = chatModel.call(new Prompt(prompt)).getResult().getOutput().getText();
		return Map.of(AgenticRagState.ANSWER, answer != null ? answer.trim() : "");
	}

	private static String formatDocuments(List<String> documents) {
		StringBuilder context = new StringBuilder();
		for (int i = 0; i < documents.size(); i++) {
			if (i > 0) {
				context.append("\n");
			}
			context.append("[").append(i + 1).append("] ").append(documents.get(i));
		}
		return context.toString();
	}

}
