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
package com.alibaba.cloud.ai.agent.agentscope;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.agent.flow.agent.SequentialAgent;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.streaming.RunEvent;
import com.alibaba.cloud.ai.graph.streaming.StreamOptions;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.Agent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.InMemoryAgentStateStore;
import io.agentscope.core.state.LegacyStateLoader;
import io.agentscope.core.state.legacy.ToolkitState;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ToolContext;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** These tests run real native agents and real graph executors with no provider or shared workspace. */
class AgentScopeNativeTest {

	@TempDir
	Path workspace;

	private final InMemoryAgentStateStore store = new InMemoryAgentStateStore();

	private Agent agent(boolean harness, Model model, Toolkit toolkit) {
		if (harness) {
			return HarnessAgent.builder().name("worker").workspace(workspace).stateStore(store)
					.disableMemoryHooks().disableMemoryTools().disableWebTools().disableFilesystemTools()
					.model(model).toolkit(toolkit).build();
		}
		return ReActAgent.builder().name("worker").stateStore(store).model(model).toolkit(toolkit).build();
	}

	private static class Echo implements Model {

		@Override
		public String getModelName() {
			return "test-model";
		}

		@Override
		public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
			String text = messages.stream().filter(m -> m.getRole() == MsgRole.USER)
					.map(Msg::getTextContent).filter(s -> s != null && s.startsWith("task-"))
					.collect(Collectors.joining("|"));
			return Flux.just(ChatResponse.builder().id(UUID.randomUUID().toString())
					.content(List.of(TextBlock.builder().text(text).build())).build());
		}

	}

	private static RunnableConfig config(String user, String thread) {
		return RunnableConfig.builder().threadId(thread).addMetadata("userId", user).build();
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void nativeHistoryIsIsolatedByUserThreadAndNode(boolean harness) throws Exception {
		var nativeAgent = agent(harness, new Echo(), new Toolkit());
		try (var owner = (AutoCloseable) nativeAgent) {
			var worker = AgentScopeAgent.from(nativeAgent).agentManagedHistory(true).build();
			var a = config("alice", "room");
			var b = config("bob", "room");
			assertThat(worker.call("task-a", a).getText()).isEqualTo("task-a");
			assertThat(worker.call("task-b", b).getText()).isEqualTo("task-b");
			assertThat(worker.call(List.of(new UserMessage("task-a"), new AssistantMessage("task-a"),
					new UserMessage("task-next")), a).getText()).isEqualTo("task-a|task-next");
			assertThat(worker.call("task-other", config("alice", "other")).getText()).isEqualTo("task-other");
			var other = AgentScopeAgent.from(nativeAgent).name("other").agentManagedHistory(true).build();
			assertThat(other.call("task-path", a).getText()).isEqualTo("task-path");
			for (String task : List.of("task-1", "task-2")) {
				assertThat(worker.call(task).getText()).isEqualTo(task);
				assertThat(worker.call(task, RunnableConfig.builder().threadId("anonymous").build()).getText())
						.isEqualTo(task);
			}
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void graphOwnsHistoryAndOnlyAppendsTheDelta(boolean harness) throws Exception {
		var nativeAgent = agent(harness, new Echo(), new Toolkit());
		try (var owner = (AutoCloseable) nativeAgent) {
			var worker = AgentScopeAgent.from(nativeAgent).outputKey("answer").outputType(String.class).build();
			var graph = new StateGraph("parent", () -> Map.of("messages", new AppendStrategy(), "answer", KeyStrategy.REPLACE));
			graph.addNode("worker", worker.asNode()).addEdge(START, "worker").addEdge("worker", END);
			var compiled = graph.compile(CompileConfig.builder().saverConfig(SaverConfig.builder()
					.register(MemorySaver.builder().build()).build()).build());
			var a = config("alice", "a");
			var first = compiled.invoke(input("task-a"), a).orElseThrow();
			var firstReplyId = messages(first).get(1).getMetadata().get("messageId");
			assertThat(firstReplyId).isNotNull();
			var b = compiled.invoke(input("task-b"), config("bob", "b")).orElseThrow();
			assertThat(messages(b)).extracting(Message::getText).containsExactly("task-b", "task-b");
			var second = compiled.invoke(input("task-next"), a).orElseThrow();
			assertThat(messages(second)).extracting(Message::getText)
					.containsExactly("task-a", "task-a", "task-next", "task-a|task-next");
			assertThat(messages(second).get(1).getMetadata()).containsEntry("messageId", firstReplyId);
			assertThat(messages(second).get(3).getMetadata().get("messageId")).isNotEqualTo(firstReplyId);
			assertThat(second.value("answer")).contains("task-a|task-next");
			assertThat(store.getSessionCount()).isZero();
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void flowUsesExplicitInputAndKeepsPrivateOutputOutOfParentHistory(boolean harness) throws Exception {
		var nativeAgent = agent(harness, new Echo(), new Toolkit());
		try (var owner = (AutoCloseable) nativeAgent) {
			var first = AgentScopeAgent.from(nativeAgent).name("first").outputKey("draft")
					.includeContents(false).publishMessages(false).build();
			var second = AgentScopeAgent.from(nativeAgent).name("second").inputKey("draft")
					.instruction("task-review {items}").outputKey("answer").outputType(String.class).build();
			var flow = SequentialAgent.builder().name("review").subAgents(List.of(first, second)).build();
			var result = flow.invoke(Map.of("messages", List.of(new UserMessage("task-start")),
					"items", List.of("one", "two"))).orElseThrow();
			assertThat(result.value("draft").orElseThrow()).isInstanceOf(AssistantMessage.class);
			assertThat(result.value("answer")).contains("task-review [one, two]");
			assertThat(messages(result)).extracting(Message::getText).containsExactly("task-start", "task-review [one, two]");
		}
	}

	@Test
	void migratesOnlyVerifiedLegacyKeysToExplicitUserAndNode() throws Exception {
		var old = new InMemoryAgentStateStore();
		String oldKey = "room_worker";
		var previous = Msg.builder().name("user").role(MsgRole.USER).textContent("task-legacy").build();
		old.save(null, oldKey, "memory_messages", List.of(previous));
		old.save(null, oldKey, "toolkit_activeGroups", new ToolkitState(List.of("sales")));
		// An unrelated legacy plan entry is not interpreted as 2.x plan mode.
		old.save(null, oldKey, "planNotebook_state", previous);
		var legacy = LegacyStateLoader.loadFromLegacySession(old, null, oldKey);
		assertThat(legacy.getContext()).extracting(Msg::getId).containsExactly(previous.getId());
		assertThat(legacy.getToolContext().getActivatedGroups()).contains("sales");
		assertThat(legacy.getPlanModeContext().isPlanActive()).isFalse();
		String address = AgentScopeAgent.sessionId("room", "worker");
		var target = AgentState.builder().userId("alice").sessionId(address)
				.context(legacy.getContext()).toolContext(legacy.getToolContext()).build();
		store.save("alice", address, "agent_state", target);
		try (var worker = AgentScopeAgent.fromBuilder(ReActAgent.builder().name("worker").model(new Echo()))
				.name("worker").session(store).build()) {
			assertThat(worker.call("task-next", config("alice", "room")).getText()).isEqualTo("task-legacy|task-next");
			assertThat(worker.call("task-new", config("bob", "room")).getText()).isEqualTo("task-new");
		}
		assertThat(old.get(null, oldKey, "planNotebook_state", Msg.class)).isPresent();
	}

	public static class Transfer {
		@Tool(name = "transfer", description = "Transfer the order")
		public String transfer(@ToolParam(name = "reason", description = "Transfer reason") String reason,
				ToolContext context) {
			var snapshot = ToolContextHelper.getState(context).orElseThrow();
			var order = snapshot.value("order").orElseThrow();
			var thread = ToolContextHelper.getConfig(context).orElseThrow().threadId().orElse("none");
			snapshot.updateState(Map.of("order", "local-change"));
			var writes = ToolContextHelper.getStateForUpdate(context).orElseThrow();
			writes.put("observed", order + "/" + thread);
			return "ok";
		}

		@Tool(name = "confirm", description = "Confirm the transfer")
		public String confirm(ToolContext context) {
			if (AgentScopeToolState.staged(context).containsKey("observed")) {
				ToolContextHelper.getStateForUpdate(context).orElseThrow().put("active_agent", "sales");
			}
			return "confirmed";
		}
	}

	private static class TransferModel extends Echo {
		@Override
		public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
			if (messages.stream().noneMatch(m -> m.hasContentBlocks(ToolResultBlock.class))) {
				return Flux.just(ChatResponse.builder().id("transfer-step")
						.content(List.of(new ToolUseBlock("transfer-id", "transfer", Map.of("reason", "billing")))).build());
			}
			if (messages.stream().flatMap(m -> m.getContentBlocks(ToolResultBlock.class).stream())
					.noneMatch(result -> "confirm-id".equals(result.getId()))) {
				return Flux.just(ChatResponse.builder().id("confirm-step")
						.content(List.of(new ToolUseBlock("confirm-id", "confirm", Map.of()))).build());
			}
			return super.stream(messages, tools, options);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void parsedArgumentsAreVisibleBeforeTheToolResultOnBothStreams(boolean harness) throws Exception {
		var toolkit = new Toolkit();
		toolkit.registerTool(new Transfer());
		var nativeAgent = agent(harness, new TransferModel(), toolkit);
		try (var owner = (AutoCloseable) nativeAgent) {
			var worker = AgentScopeAgent.from(nativeAgent).build();
			var graph = new StateGraph().addNode("worker", worker.asNode())
					.addEdge(START, "worker").addEdge("worker", END)
					.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().build()).build());
			var request = Map.<String, Object>of("order", "42", "input", "task-42");
			var outputs = graph.stream(request, config("alice", "stream"))
					.ofType(StreamingOutput.class).map(StreamingOutput::message)
					.filter(message -> message instanceof ToolResponseMessage
							|| message instanceof AssistantMessage answer && !answer.getToolCalls().isEmpty())
					.collectList().block();
			assertThat(outputs).hasSize(4);
			assertThat(((AssistantMessage) outputs.get(0)).getToolCalls().get(0).arguments()).contains("billing");
			assertThat(outputs.get(1)).isInstanceOf(ToolResponseMessage.class);
			var options = new StreamOptions(Set.of(RunEvent.Channel.MESSAGES), true, false, true, 256, 65536);
			var calls = graph.streamEvents(request, config("alice", "events"), options)
					.map(RunEvent::data).ofType(RunEvent.ModelCompleted.class)
					.flatMapIterable(completion -> completion.message().getToolCalls()).collectList().block();
			assertThat(calls).extracting(AssistantMessage.ToolCall::id).containsExactly("transfer-id", "confirm-id");
			assertThat(calls.get(0).arguments()).contains("billing");
			assertThat(calls.get(1).arguments()).isEqualTo("{}");
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void concurrentHandoffKeepsContextAndToolPairsLocal(boolean harness) throws Exception {
		var toolkit = new Toolkit();
		toolkit.registerTool(new Transfer());
		var nativeAgent = agent(harness, new TransferModel(), toolkit);
		try (var owner = (AutoCloseable) nativeAgent) {
			var worker = AgentScopeAgent.from(nativeAgent).returnReasoningContents(true).outputKey("answer").build();
			var graph = new StateGraph("handoff", () -> Map.of("messages", new AppendStrategy(),
					"answer", KeyStrategy.REPLACE, "active_agent", KeyStrategy.REPLACE, "observed", KeyStrategy.REPLACE));
			graph.addNode("worker", worker.asNode());
			graph.addNode("sales", node_async(state -> Map.of("receipt", state.value("observed").orElseThrow())));
			graph.addEdge(START, "worker").addConditionalEdges("worker",
					edge_async(state -> state.value("active_agent", String.class).orElseThrow()), Map.of("sales", "sales"));
			graph.addEdge("sales", END);
			// Concurrent independent requests, including two with the same business id.
			// A checkpointed graph permits only one active writer per thread.
			var compiled = graph.compile(CompileConfig.builder().saverConfig(SaverConfig.builder().build()).build());
			var futures = List.of("a", "b", "a", "none").stream().map(id -> CompletableFuture.runAsync(() -> {
				String order = UUID.randomUUID().toString();
				var config = id.equals("none") ? RunnableConfig.builder().build() : config("user", id);
				var result = compiled.invoke(Map.of("order", order,
						"messages", List.of(new UserMessage("task-" + order))), config).orElseThrow();
				assertThat(result.value("receipt")).contains(order + "/" + id);
				assertThat(result.value("order")).contains(order);
				var messages = messages(result);
				assertThat(messages).hasSize(6);
				assertThat(((AssistantMessage) messages.get(1)).getToolCalls().get(0).id()).isEqualTo("transfer-id");
				assertThat(((AssistantMessage) messages.get(1)).getToolCalls().get(0).arguments()).contains("billing");
				assertThat(((ToolResponseMessage) messages.get(2)).getResponses().get(0).id()).isEqualTo("transfer-id");
				assertThat(((AssistantMessage) messages.get(3)).getToolCalls().get(0).id()).isEqualTo("confirm-id");
				assertThat(((ToolResponseMessage) messages.get(4)).getResponses().get(0).id()).isEqualTo("confirm-id");
				assertThat(messages.get(5).getText()).isEqualTo("task-" + order);
				assertThat(result.value("answer")).contains(messages.get(5));
			})).toList();
			CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(45, TimeUnit.SECONDS);
		}
	}

	public static class Counter {
		@Tool(name = "count", description = "Accumulate a total")
		public String count(ToolContext context) {
			ToolContextHelper.getStateForUpdate(context).orElseThrow().put("total", 1);
			return "counted";
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void twoToolsInOneBatchRequireAnExplicitReducer(boolean harness) throws Exception {
		var toolkit = new Toolkit();
		toolkit.registerTool(new Counter());
		var model = new Echo() {
			@Override
			public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
				if (messages.stream().noneMatch(message -> message.hasContentBlocks(ToolResultBlock.class))) {
					return Flux.just(ChatResponse.builder().id("batch")
							.content(List.of(new ToolUseBlock("count-1", "count", Map.of()),
									new ToolUseBlock("count-2", "count", Map.of()))).build());
				}
				return super.stream(messages, tools, options);
			}
		};
		var nativeAgent = agent(harness, model, toolkit);
		try (var owner = (AutoCloseable) nativeAgent) {
			var strict = AgentScopeAgent.from(nativeAgent).build();
			assertThatThrownBy(() -> strict.invoke("task-conflict"))
					.hasStackTraceContaining("Conflicting tool updates for total");
			var reduced = AgentScopeAgent.from(nativeAgent).returnReasoningContents(true)
					.toolReducer("total", (left, right) -> (int) left + (int) right).build();
			var state = reduced.invoke("task-count").orElseThrow();
			assertThat(state.value("total")).contains(2);
			assertThat(messages(state)).hasSize(5);
			assertThat(((AssistantMessage) messages(state).get(1)).getToolCalls()).hasSize(2);
		}
	}

	private static Map<String, Object> input(String text) {
		return Map.of("messages", List.of(new UserMessage(text)));
	}

	@SuppressWarnings("unchecked")
	private static List<Message> messages(OverAllState state) {
		return (List<Message>) state.value("messages").orElseThrow();
	}

}
