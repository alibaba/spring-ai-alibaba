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
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Agentic RAG multi-agent pattern example.
 *
 * <p>The graph decides per question whether retrieval is needed, answers from the
 * product knowledge base, and uses an LLM quality gate to retry retrieval with a
 * refined query when the answer is incomplete.</p>
 */
@SpringBootApplication
public class AgenticRagApplication {

	private static final Logger log = LoggerFactory.getLogger(AgenticRagApplication.class);

	public static void main(String[] args) {
		SpringApplication.run(AgenticRagApplication.class, args);
	}

	@Bean
	public ApplicationListener<ApplicationReadyEvent> applicationReadyEventListener(Environment environment) {
		return event -> {
			String port = environment.getProperty("server.port", "8080");
			String contextPath = environment.getProperty("server.servlet.context-path", "");
			String accessUrl = "http://localhost:" + port + contextPath + "/chatui/index.html";
			log.info("Agentic RAG example is ready. Chat with agent 'agentic_rag': {}", accessUrl);
		};
	}

}
