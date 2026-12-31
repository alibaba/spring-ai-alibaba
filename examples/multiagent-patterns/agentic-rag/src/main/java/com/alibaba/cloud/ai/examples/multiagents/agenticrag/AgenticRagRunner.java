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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Runs four agentic RAG demo scenarios when {@code agentic-rag.runner.enabled=true}:
 *
 * <ol>
 * <li>a product question that needs one retrieval round;</li>
 * <li>a conversational message routed directly without retrieval;</li>
 * <li>a comparison question that can trigger a second retrieval round;</li>
 * <li>a product question about facts missing from the knowledge base, which is
 * still routed to retrieval rather than answered ungrounded.</li>
 * </ol>
 */
@Component
@ConditionalOnProperty(name = "agentic-rag.runner.enabled", havingValue = "true")
public class AgenticRagRunner implements ApplicationRunner {

	private static final Logger log = LoggerFactory.getLogger(AgenticRagRunner.class);

	private final AgenticRagService agenticRagService;

	public AgenticRagRunner(AgenticRagService agenticRagService) {
		this.agenticRagService = agenticRagService;
	}

	@Override
	public void run(ApplicationArguments args) throws Exception {
		runScenario("1/4 retrieval question",
				"How much does the Pro plan cost, and what API rate limit applies to Pro?");
		runScenario("2/4 conversational message",
				"Hi! Thanks for your help, that's all for now.");
		runScenario("3/4 comparison question",
				"Compare the Starter and Pro plans, including SSO, audit logs, and pricing.");
		runScenario("4/4 unknown product fact",
				"Does Acme Cloud offer on-premise GPU clusters for training?");
	}

	private void runScenario(String label, String question) throws Exception {
		AgenticRagService.AgenticRagResult result = agenticRagService.run(question);
		log.info("Scenario {}", label);
		log.info("  Question: {}", result.question());
		log.info("  Route: {} (retrieval rounds: {})", result.route(), result.retrievalRounds());
		log.info("  Answer: {}", result.answer());
	}

}
