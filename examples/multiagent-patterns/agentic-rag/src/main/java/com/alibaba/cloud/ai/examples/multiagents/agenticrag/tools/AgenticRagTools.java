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
package com.alibaba.cloud.ai.examples.multiagents.agenticrag.tools;

import com.alibaba.cloud.ai.examples.multiagents.agenticrag.AgenticRagService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

/**
 * Tool exposing the agentic RAG graph to the Studio entry agent.
 */
public class AgenticRagTools {

	private static final Logger log = LoggerFactory.getLogger(AgenticRagTools.class);

	private final AgenticRagService agenticRagService;

	public AgenticRagTools(AgenticRagService agenticRagService) {
		this.agenticRagService = agenticRagService;
	}

	@Tool(name = "answer_question",
			description = "Answer a user question with the agentic RAG graph. "
					+ "The graph decides whether retrieval is needed and retries retrieval when the answer is incomplete.")
	public String answerQuestion(@ToolParam(description = "The user's question") String question) {
		try {
			return agenticRagService.run(question).answer();
		}
		catch (Exception ex) {
			log.error("Agentic RAG graph failed for question: {}", question, ex);
			return "Unable to answer the question right now: " + ex.getMessage();
		}
	}

}
