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

import java.util.Locale;
import java.util.Map;

/**
 * LLM classifier that decides whether a question needs knowledge base retrieval.
 *
 * <p>Conversational messages (greetings, small talk) are routed directly to the
 * answer node. Any question about product facts, and any unparseable model output,
 * is routed to retrieval so that factual questions are never answered ungrounded.</p>
 */
public class ClassifyNode implements NodeAction {

	private static final String CLASSIFY_PROMPT = """
			You are a router for a product support assistant backed by a product knowledge base.
			Decide whether answering the user's question requires looking up the product knowledge base.

			Reply RETRIEVE if the question asks about product features, pricing, plans, limits, \
			refunds, policies, support, troubleshooting, or any other factual product detail.
			Reply DIRECT only for greetings, thanks, small talk, or questions that need no product facts.

			Respond with exactly one word: RETRIEVE or DIRECT.

			Question: %s
			""";

	private final ChatModel chatModel;

	public ClassifyNode(ChatModel chatModel) {
		this.chatModel = chatModel;
	}

	@Override
	public Map<String, Object> apply(OverAllState state) throws Exception {
		String question = AgenticRagState.string(state, AgenticRagState.QUESTION, "");
		String output = chatModel.call(new Prompt(CLASSIFY_PROMPT.formatted(question)))
				.getResult()
				.getOutput()
				.getText();
		return Map.of(
				AgenticRagState.ROUTE, parseRoute(output),
				AgenticRagState.QUERY, question);
	}

	/**
	 * Parse the classifier output. Unrecognized output defaults to retrieval so that
	 * factual questions stay grounded in the knowledge base.
	 */
	static String parseRoute(String output) {
		if (output == null) {
			return AgenticRagState.ROUTE_RETRIEVAL;
		}
		String normalized = output.trim().toUpperCase(Locale.ROOT);
		if (normalized.startsWith("DIRECT")) {
			return AgenticRagState.ROUTE_DIRECT;
		}
		if (normalized.startsWith("RETRIEVE") || normalized.startsWith("RETRIEVAL")) {
			return AgenticRagState.ROUTE_RETRIEVAL;
		}
		if (normalized.contains("RETRIEVE") || normalized.contains("RETRIEVAL")) {
			return AgenticRagState.ROUTE_RETRIEVAL;
		}
		if (normalized.contains("DIRECT")) {
			return AgenticRagState.ROUTE_DIRECT;
		}
		return AgenticRagState.ROUTE_RETRIEVAL;
	}

}
