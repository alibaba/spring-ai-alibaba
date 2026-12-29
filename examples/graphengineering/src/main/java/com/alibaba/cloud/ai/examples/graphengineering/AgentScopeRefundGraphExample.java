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
package com.alibaba.cloud.ai.examples.graphengineering;

import com.alibaba.cloud.ai.agent.agentscope.AgentScopeAgent;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.internal.node.ParallelNode;
import com.alibaba.cloud.ai.graph.state.strategy.MessageIdStrategy;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.harness.agent.HarnessAgent;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;

/** Offline refund review. The graph only assesses eligibility and never submits a payment. */
public class AgentScopeRefundGraphExample {

	public record Decision(String orderId, boolean eligible) {
	}

	public static void main(String[] args) throws Exception {
		var classifier = new LocalModel(question -> question.contains("refund") ? "refund" : "other");
		var reviewer = new LocalModel(task -> {
			boolean eligible = task.equals("Review refund for order-42 with status returned");
			return "{\"orderId\":\"order-42\",\"eligible\":" + eligible + "}";
		});
		try (var react = ReActAgent.builder().name("classify").model(classifier).build();
				var harness = HarnessAgent.builder().name("review").model(reviewer)
						.workspace(Files.createTempDirectory("refund-review-")).stateStore(new InMemoryAgentStateStore())
						.disableFilesystemTools().disableWebTools().disableMemoryHooks().disableMemoryTools().build()) {
			var classify = AgentScopeAgent.from(react).inputKey("request")
					.outputKey("intent").outputType(String.class).publishMessages(false).build();
			var review = AgentScopeAgent.from(harness).includeContents(false)
					.instruction("Review {intent} for {orderId} with status {status}")
					.outputKey("decision").outputType(Decision.class).build();

			var graph = new StateGraph("refund", () -> Map.of("messages", new MessageIdStrategy(),
					"intent", KeyStrategy.REPLACE, "decision", KeyStrategy.REPLACE));
			graph.addNode("classify", classify.asNode()).addNode("review", review.asNode())
					.addEdge(START, "classify").addEdge("classify", "review").addEdge("review", END);
			var compiled = graph.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().build()).build());
			var state = compiled.invoke(Map.of("request", "Can I get a refund?", "orderId", "order-42",
					"status", "returned")).orElseThrow();
			var decision = state.value("decision", Decision.class).orElseThrow();
			System.out.println(decision);
		}
		finally {
			ParallelNode.shutdownDefaultExecutor();
			Schedulers.shutdownNow();
		}
	}

	// Replace with application models to use the same graph with a model provider.
	private record LocalModel(Function<String, String> answer) implements Model {
		@Override
		public String getModelName() {
			return "local";
		}

		@Override
		public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
			var task = messages.stream().filter(msg -> msg.getRole() == MsgRole.USER)
					.reduce((first, last) -> last).orElseThrow().getTextContent();
			return Flux.just(ChatResponse.builder().content(List.of(TextBlock.builder()
					.text(answer.apply(task)).build())).build());
		}
	}

}
