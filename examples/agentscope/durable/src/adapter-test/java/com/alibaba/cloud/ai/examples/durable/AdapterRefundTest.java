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
package com.alibaba.cloud.ai.examples.durable;

import com.alibaba.cloud.ai.agent.durable.DurableAgent;
import com.alibaba.cloud.ai.agent.durable.DurableGateway;
import com.alibaba.cloud.ai.agent.durable.EmbeddedDurable;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata.ToolFeedback;
import com.alibaba.cloud.ai.graph.action.NodePause;
import io.agentscope.core.tool.ToolValidator;
import io.agentscope.core.util.JsonSchemaUtils;
import io.agentscope.durable.DurableJson;
import io.agentscope.durable.DurableRuntime;
import io.agentscope.durable.HarnessAdapter;
import io.agentscope.durable.DurableTypes.SessionKey;
import io.agentscope.durable.DurableTypes.ThreadKey;
import io.agentscope.durable.TransactionalSessionBackend;
import io.agentscope.extensions.durable.jdbc.JdbcRecordStore;
import io.agentscope.durable.saa.SpringAIAlibabaAdapter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.StructuredOutputValidationAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.BooleanNode;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdapterRefundTest {

	@TempDir
	Path directory;

	record Refund(boolean paid) {
	}

	@Test
	void bothAutomaticSchemaGeneratorsAndValidatorsShareAClasspath() {
		assertNotNull(StructuredOutputValidationAdvisor.builder().outputType(Refund.class).build());
		var schema = JsonSchemaUtils.generateSchemaFromClass(Refund.class);
		assertEquals(schema, JsonSchemaUtils.generateSchemaFromType(Refund.class));
		assertTrue(schema.get("properties").toString().contains("paid"));
		assertNull(ToolValidator.validateJsonOutput(DurableJson.parse("{\"paid\":true}"), schema));
		var invalid = ToolValidator.validateJsonOutput(DurableJson.parse("{\"paid\":42}"), schema);
		assertNotNull(invalid);
		assertTrue(invalid.contains("paid") && !invalid.startsWith("Schema validation error"), invalid);
	}

	@Test
	void springAndDurableValidateInOneJvm() throws Exception {
		for (var type : List.of(DurableAgent.class, DurableRuntime.class, SpringAIAlibabaAdapter.class)) {
			assertTrue(type.getProtectionDomain().getCodeSource().getLocation().getPath().endsWith(".jar"));
		}
		var calls = new AtomicInteger();
		ChatModel model = prompt -> {
			String reply = calls.incrementAndGet() == 1 ? "{\"paid\":42}" : "{\"paid\":true}";
			return new ChatResponse(List.of(new Generation(new AssistantMessage(reply))));
		};
		var validation = StructuredOutputValidationAdvisor.builder()
				.outputJsonSchema("{\"type\":\"object\",\"properties\":{\"paid\":{\"type\":\"boolean\"}},\"required\":[\"paid\"]}")
				.maxRepeatAttempts(1).build();
		var client = ChatClient.builder(model).defaultAdvisors(validation).build();
		assertEquals("{\"paid\":true}", client.prompt("order").call().content());
		assertEquals(2, calls.get());
		client.prompt("again").call().content();
		assertEquals(3, calls.get());

		try (var runtime = RefundExample.host(directory.resolve("refund.db"))) {
			var local = new EmbeddedDurable(runtime);
			assertEquals("INVALID", assertThrows(DurableGateway.Failure.class,
					() -> local.invoke("submit", JsonMapper.builder().build().createObjectNode())).code());
		}
		assertEquals("paid order-42", RefundExample.refund(directory, bankGraph()));
	}

	@Test
	void approvalRoundTripAcrossTwoHosts() throws Exception {
		var graph = new StateGraph().addNode("review", (state, config) -> {
			if (config.metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY).orElse(null) instanceof InterruptionMetadata feedback) {
				var decision = feedback.toolFeedbacks().get(0);
				assertEquals("call-42", decision.getId());
				return CompletableFuture.completedFuture(Map.of("output", decision.getResult().name()));
			}
			var review = ToolFeedback.builder().name("refund").id("call-42").arguments("{\"order\":42}").build();
			var pause = InterruptionMetadata.builder("review", state).interruptionId("review-42").addToolFeedback(review).build();
			return CompletableFuture.completedFuture(new NodePause(pause).withUpdates(Map.of()));
		}).addEdge(StateGraph.START, "review").addEdge("review", StateGraph.END);
		var database = directory.resolve("review.db");
		var parent = directory.resolve("parent");
		ThreadKey thread;
		try (var runtime = approvalHost(graph, database)) {
			var local = new EmbeddedDurable(runtime);
			var task = new OrderGraph(local, parent).submit();
			thread = new ThreadKey(new SessionKey(task.namespace(), task.sessionId()), task.threadId());
			runtime.tick(thread);
			var interactions = task.interactions(local);
			assertEquals(1, interactions.size());
			var id = interactions.get(0).path("id").asString();
			var receipt = task.respond(local, "approve", id, BooleanNode.TRUE);
			assertEquals(receipt, task.respond(local, "approve", id, BooleanNode.TRUE));
		}
		try (var runtime = approvalHost(graph, database)) {
			runtime.tick(thread);
			assertEquals("APPROVED", new OrderGraph(new EmbeddedDurable(runtime), parent).completed());
		}
	}

	private static DurableRuntime approvalHost(StateGraph graph, Path database) {
		return DurableRuntime.builder().backend(new TransactionalSessionBackend(JdbcRecordStore.sqlite(database)))
				.harness("refund-flow", "v1", SpringAIAlibabaAdapter.forGraph(graph)).build();
	}

	private static HarnessAdapter bankGraph() throws Exception {
		var flow = new StateGraph().addNode("bank", (state, config) -> {
			var feedback = config.metadata(RunnableConfig.HUMAN_FEEDBACK_METADATA_KEY).orElse(null);
			if (feedback instanceof InterruptionMetadata receipt && receipt.metadata("response").isPresent()) {
				var result = receipt.metadata("response").orElseThrow();
				if (!"\"paid\"".equals(result)) {
					throw new IllegalArgumentException("Unexpected bank response");
				}
				return CompletableFuture.completedFuture(Map.of("output", "paid " + state.value("input").orElseThrow()));
			}
			var pause = InterruptionMetadata.builder("bank", state).interruptionId("bank").build();
			return CompletableFuture.completedFuture(new NodePause(pause).withUpdates(Map.of()));
		}).addEdge(StateGraph.START, "bank").addEdge("bank", StateGraph.END);
		return SpringAIAlibabaAdapter.forGraph(flow);
	}

}
