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

import com.alibaba.cloud.ai.examples.multiagents.agenticrag.node.AnswerNode;
import com.alibaba.cloud.ai.examples.multiagents.agenticrag.node.CheckNode;
import com.alibaba.cloud.ai.examples.multiagents.agenticrag.node.ClassifyNode;
import com.alibaba.cloud.ai.examples.multiagents.agenticrag.node.RetrieveNode;
import com.alibaba.cloud.ai.examples.multiagents.agenticrag.tools.AgenticRagTools;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * Configures the agentic RAG graph:
 * classify → (retrieve → answer → check)* → END.
 *
 * <p>Unlike the fixed-pipeline RAG workflow in
 * {@code examples/multiagent-patterns/workflow}, retrieval is not mandatory and is not
 * performed just once. An LLM classifier decides whether retrieval is needed, and an
 * LLM quality gate can refine the query and retry retrieval a bounded number of times.</p>
 */
@Configuration
public class AgenticRagConfig {

	private static final String CLASSIFY_NODE = "classify";
	private static final String RETRIEVE_NODE = "retrieve";
	private static final String ANSWER_NODE = "answer";
	private static final String CHECK_NODE = "check";

	/**
	 * Builds an in-memory product knowledge base. Seeding the vector store calls the
	 * embedding model at startup, so a valid DashScope API key is required.
	 */
	@Bean
	public VectorStore agenticRagVectorStore(EmbeddingModel embeddingModel) {
		VectorStore vectorStore = SimpleVectorStore.builder(embeddingModel).build();
		List<Document> documents = List.of(
				new Document("Acme Cloud plans: Starter costs $19 per month for 1 workspace and 10,000 API calls. "
						+ "Pro costs $99 per month for 10 workspaces and 100,000 API calls. "
						+ "Enterprise pricing is custom and includes unlimited workspaces.",
						Map.of("source", "pricing")),
				new Document("Acme Cloud charges $5 for every additional 10,000 API calls beyond the plan limit.",
						Map.of("source", "pricing")),
				new Document("Acme Cloud refund policy: new subscriptions can be refunded in full within 14 days. "
						+ "Refunds after 14 days are prorated for unused months. Refunds must be requested from the billing owner.",
						Map.of("source", "refunds")),
				new Document("Acme Cloud API rate limits: 60 requests per second per workspace on Pro, "
						+ "and 10 requests per second per workspace on Starter. Rate-limited requests return HTTP 429 "
						+ "with a Retry-After header.",
						Map.of("source", "api-limits")),
				new Document("Acme Cloud Pro plan includes audit logs, single sign-on (SSO), role-based access control, "
						+ "and priority email support with a one business day response target. Starter does not include SSO or audit logs.",
						Map.of("source", "features")),
				new Document("Acme Cloud supports webhooks for workspace events. Up to 10 webhook endpoints can be "
						+ "registered per workspace, with automatic retries for up to 24 hours.",
						Map.of("source", "features")),
				new Document("Acme Cloud data retention: workspace data is retained for 30 days after account cancellation "
						+ "and can be exported as JSON or CSV before deletion. Enterprise customers can request a 90-day catalog export.",
						Map.of("source", "policy")),
				new Document("Acme Cloud support hours: standard support is available Monday to Friday, 9am to 6pm UTC. "
						+ "Enterprise plans include 24/7 emergency support for production incidents.",
						Map.of("source", "support")),
				new Document("Acme Cloud has a service level objective of 99.9% monthly uptime for Pro and Enterprise. "
						+ "Planned maintenance is announced at least 72 hours in advance and usually lasts under 30 minutes.",
						Map.of("source", "support")),
				new Document("Acme Cloud is a SaaS platform for workflow automation and API integrations. "
						+ "It does not provide virtual machines or bare-metal servers.",
						Map.of("source", "features")));
		vectorStore.add(documents);
		return vectorStore;
	}

	@Bean
	public CompiledGraph agenticRagGraph(ChatModel chatModel, VectorStore agenticRagVectorStore,
			@Value("${agentic-rag.max-retries:2}") int maxRetries,
			@Value("${agentic-rag.top-k:5}") int topK) throws GraphStateException {
		StateGraph graph = new StateGraph("agentic_rag", () -> {
			Map<String, KeyStrategy> strategies = new HashMap<>();
			strategies.put(AgenticRagState.QUESTION, new ReplaceStrategy());
			strategies.put(AgenticRagState.QUERY, new ReplaceStrategy());
			strategies.put(AgenticRagState.ROUTE, new ReplaceStrategy());
			// Append with deduplication preserves documents from earlier retrieval rounds.
			strategies.put(AgenticRagState.DOCUMENTS, new AppendStrategy(false));
			strategies.put(AgenticRagState.ANSWER, new ReplaceStrategy());
			strategies.put(AgenticRagState.RETRIEVAL_ROUNDS, new ReplaceStrategy());
			strategies.put(AgenticRagState.CHECK_DECISION, new ReplaceStrategy());
			return strategies;
		});

		graph.addNode(CLASSIFY_NODE, node_async(new ClassifyNode(chatModel)))
				.addNode(RETRIEVE_NODE, node_async(new RetrieveNode(agenticRagVectorStore, topK)))
				.addNode(ANSWER_NODE, node_async(new AnswerNode(chatModel)))
				.addNode(CHECK_NODE, node_async(new CheckNode(chatModel, maxRetries)))
				.addEdge(START, CLASSIFY_NODE)
				.addConditionalEdges(CLASSIFY_NODE,
						edge_async(state -> AgenticRagState.string(state, AgenticRagState.ROUTE,
								AgenticRagState.ROUTE_RETRIEVAL)),
						Map.of(AgenticRagState.ROUTE_RETRIEVAL, RETRIEVE_NODE,
								AgenticRagState.ROUTE_DIRECT, ANSWER_NODE))
				.addEdge(RETRIEVE_NODE, ANSWER_NODE)
				.addConditionalEdges(ANSWER_NODE,
						edge_async(state -> AgenticRagState.string(state, AgenticRagState.ROUTE,
								AgenticRagState.ROUTE_RETRIEVAL)),
						Map.of(AgenticRagState.ROUTE_RETRIEVAL, CHECK_NODE,
								AgenticRagState.ROUTE_DIRECT, END))
				.addConditionalEdges(CHECK_NODE,
						edge_async(state -> AgenticRagState.string(state, AgenticRagState.CHECK_DECISION,
								AgenticRagState.DECISION_DONE)),
						Map.of(AgenticRagState.DECISION_RETRY, RETRIEVE_NODE,
								AgenticRagState.DECISION_DONE, END));

		// Use an empty SaverConfig so each run starts with fresh state and no checkpoints accumulate.
		return graph.compile(CompileConfig.builder()
				.saverConfig(SaverConfig.builder().build())
				.build());
	}

	@Bean
	public AgenticRagService agenticRagService(CompiledGraph agenticRagGraph) {
		return new AgenticRagService(agenticRagGraph);
	}

	@Bean
	public AgenticRagTools agenticRagTools(AgenticRagService agenticRagService) {
		return new AgenticRagTools(agenticRagService);
	}

	@Bean
	public ReactAgent agenticRagEntryAgent(ChatModel chatModel, AgenticRagTools agenticRagTools) {
		return ReactAgent.builder()
				.name("agentic_rag_entry")
				.description("Entry agent for the agentic RAG example. Delegates product questions to the agentic RAG graph.")
				.model(chatModel)
				.methodTools(agenticRagTools)
				.instruction("""
						You are the entry point for a product support assistant.
						Use the answer_question tool to answer every product question. \
						Return the tool result to the user without adding facts of your own.
						""")
				.outputKey("final_answer")
				.inputType(String.class)
				.build();
	}

}
