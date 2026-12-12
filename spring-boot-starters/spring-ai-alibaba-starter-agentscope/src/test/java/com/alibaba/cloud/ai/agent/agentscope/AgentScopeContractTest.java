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
import com.alibaba.cloud.ai.graph.GraphResponse;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.agent.flow.node.RoutingNode;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.AgentRun;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.message.GenerateReason;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.message.URLSource;
import io.agentscope.core.state.AgentStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentScopeContractTest {

	private final ReActAgent nativeAgent = mock(ReActAgent.class);
	private final AtomicReference<AgentRun<AgentEvent>> handle = new AtomicReference<>();
	private final AtomicInteger subscriptions = new AtomicInteger();

	private AgentScopeAgent.AgentScopeAgentBuilder agent(Flux<AgentEvent> events) {
		when(nativeAgent.prepareRun(anyList(), any(RuntimeContext.class))).thenAnswer(invocation -> {
			var run = AgentRun.create("test", () -> events.doOnSubscribe(s -> subscriptions.incrementAndGet()));
			handle.set(run);
			return run;
		});
		return AgentScopeAgent.from(nativeAgent).name("review");
	}

	private static AgentResultEvent result(String text, GenerateReason reason) {
		return new AgentResultEvent(Msg.builder().role(MsgRole.ASSISTANT).name("test").id("answer-id")
				.textContent(text).generateReason(reason).build());
	}

	@Test
	void preservesRolesIdsOrderedPartsAndMedia() {
		var system = new SystemMessage("rules");
		assertThat(AgentScopeMessageUtils.toAgentScopeMessage(system).getRole()).isEqualTo(MsgRole.SYSTEM);
		var original = Msg.builder().id("m1").name("worker").role(MsgRole.ASSISTANT)
				.metadata(Map.of("ticket", 42))
				.content(ThinkingBlock.builder().thinking("analysis").build(), TextBlock.builder().text("one").build(),
						new ImageBlock(new URLSource("https://example.org/diagram.png", "image/png")),
						TextBlock.builder().text("two").build(), new ToolUseBlock("t1", "record", Map.of("value", 1)))
				.build();
		var message = AgentScopeMessageUtils.toAssistantMessage(original);
		var copy = AgentScopeMessageUtils.toAgentScopeMessage(message);
		assertThat(copy.getId()).isEqualTo("m1");
		assertThat(copy.getMetadata()).containsEntry("ticket", 42);
		assertThat(copy.getContent()).extracting(Object::getClass)
				.containsExactly(ThinkingBlock.class, TextBlock.class, ImageBlock.class, TextBlock.class, ToolUseBlock.class);
		assertThat(copy.getFirstContentBlock(ToolUseBlock.class).getInput()).containsEntry("value", 1);
		var tool = Msg.builder().name("tool").role(MsgRole.TOOL).id("m2")
				.content(new ToolResultBlock("t1", "record", TextBlock.builder().text("ok").build())).build();
		var toolCopy = AgentScopeMessageUtils.toAgentScopeMessage(AgentScopeMessageUtils.toMessage(tool));
		assertThat(toolCopy.getFirstContentBlock(ToolResultBlock.class).getId()).isEqualTo("t1");
		byte[] bytes = { 1, 2, 3 };
		var user = UserMessage.builder().text("image").media(new Media(MimeTypeUtils.IMAGE_PNG,
				new ByteArrayResource(bytes))).build();
		var userCopy = (UserMessage) AgentScopeMessageUtils.toMessage(AgentScopeMessageUtils.toAgentScopeMessage(user));
		assertThat(userCopy.getMedia().get(0).getDataAsByteArray()).containsExactly(bytes);
	}

	@Test
	void rejectsCorruptArgumentsAndUnsupportedMedia() {
		var bad = AssistantMessage.builder().toolCalls(List.of(
				new AssistantMessage.ToolCall("t1", "function", "record", "{bad"))).build();
		assertThatThrownBy(() -> AgentScopeMessageUtils.toAgentScopeMessage(bad)).hasMessageContaining("t1");
		var user = UserMessage.builder().text("pdf").media(new Media(MimeTypeUtils.parseMimeType("application/pdf"),
				new ByteArrayResource(new byte[] { 1 }))).build();
		assertThatThrownBy(() -> AgentScopeMessageUtils.toAgentScopeMessage(user)).hasMessageContaining("application/pdf");
	}

	@Test
	void explicitlySelectsInputAndRejectsMissingFields() {
		var input = new AgentScopeInput("review", "tickets", null, null);
		var state = new OverAllState(Map.of("tickets", List.of("first", new UserMessage("second"))));
		assertThat(input.resolve(state, true)).extracting(Msg::getTextContent).containsExactly("first", "second");
		assertThatThrownBy(() -> input.resolve(new OverAllState(), true)).hasMessageContainingAll("review", "tickets");
		var template = new AgentScopeInput("review", null, null, "Review {missing}");
		assertThatThrownBy(() -> template.resolve(state, false)).hasMessageContainingAll("review", "missing");
	}

	record Refund(String order, int amount) {
	}

	@Test
	void decodesTypedOutputAndSubscribesOnlyOnce() throws Exception {
		var wrapper = agent(Flux.just(new TextBlockDeltaEvent("reply", "block", "part"),
				result("{\"order\":\"x\",\"amount\":7}", GenerateReason.MODEL_STOP)))
				.outputKey("refund").outputType(Refund.class).build();
		var state = wrapper.invoke("refund request").orElseThrow();
		assertThat(state.value("refund")).contains(new Refund("x", 7));
		assertThat(subscriptions).hasValue(1);
		assertThat(state.value("messages", List.class).orElseThrow()).hasSize(2);
	}

	@Test
	void privateResultIsAvailableToCallButNotAppendedByInvoke() throws Exception {
		var wrapper = agent(Flux.just(result("private", GenerateReason.MODEL_STOP)))
				.outputKey("answer").outputType(String.class).publishMessages(false).build();
		var state = wrapper.invoke("request").orElseThrow();
		assertThat(state.value("answer")).contains("private");
		assertThat(state.value("messages", List.class).orElseThrow()).hasSize(1);
		assertThat(wrapper.call("request").getText()).isEqualTo("private");
	}

	@Test
	void rejectsMalformedOutputAndMissingOrDuplicateTerminalEvents() {
		var bad = agent(Flux.just(result("not json", GenerateReason.MODEL_STOP))).outputKey("refund")
				.outputType(Refund.class).build();
		assertThatThrownBy(() -> bad.invoke("request")).hasStackTraceContaining("invalid refund");
		var empty = agent(Flux.empty()).build();
		assertThatThrownBy(() -> empty.invoke("request")).hasStackTraceContaining("missing AgentResultEvent");
		var duplicate = agent(Flux.just(result("answer", GenerateReason.MODEL_STOP),
				result("answer", GenerateReason.MODEL_STOP))).build();
		assertThatThrownBy(() -> duplicate.invoke("request")).hasStackTraceContaining("invalid AgentResultEvent");
	}

	@ParameterizedTest
	@EnumSource(value = GenerateReason.class, names = { "MAX_ITERATIONS", "ALL_TOOLS_DENIED", "INTERRUPTED", "TOOL_CALLS" })
	void nonSuccessNeverBecomesAnAnswer(GenerateReason reason) {
		var wrapper = agent(Flux.just(result("partial", reason))).build();
		assertThatThrownBy(() -> wrapper.call("task")).hasStackTraceContaining(reason.name());
	}

	@ParameterizedTest
	@EnumSource(value = GenerateReason.class, mode = EnumSource.Mode.MATCH_ANY,
			names = "TOOL_SUSPENDED|PERMISSION_ASKING|HOST_PAUSED")
	void pauseStopsDownstreamAndDoesNotPublishTheResult(GenerateReason reason) throws Exception {
		var wrapper = agent(Flux.just(result("pending", reason))).outputKey("answer").build();
		var called = new AtomicBoolean();
		var graph = new StateGraph("parent", () -> Map.of("answer", KeyStrategy.REPLACE));
		graph.addNode("review", wrapper.asNode()).addNode("next", node_async(state -> {
			called.set(true);
			return Map.of();
		}));
		graph.addEdge(START, "review").addEdge("review", "next").addEdge("next", END);
		var last = graph.compile().invokeAndGetOutput(Map.of("input", "task"),
				RunnableConfig.builder().threadId("thread").build()).orElseThrow();
		assertThat(last).isInstanceOf(InterruptionMetadata.class);
		assertThat(((InterruptionMetadata) last).metadata("reason")).contains(reason.name());
		assertThat(last.state().value("answer")).isEmpty();
		assertThat(called).isFalse();
	}

	@Test
	@SuppressWarnings("unchecked")
	void releasesTemporarySessionBeforePublishingTheTerminalResponse() throws Exception {
		var store = mock(AgentStateStore.class);
		when(nativeAgent.getStateStore()).thenReturn(store);
		var wrapper = agent(Flux.just(result("answer", GenerateReason.MODEL_STOP))).build();
		var action = wrapper.asNode().actionFactory().apply(CompileConfig.builder().build());
		var result = action.apply(new OverAllState(Map.of("input", "task")), RunnableConfig.builder().build()).get();
		var stream = (Flux<GraphResponse<NodeOutput>>) result.get("messages");
		var done = stream.filter(GraphResponse::isDone)
				.doOnNext(response -> verify(store).delete(any(String.class), any(String.class)))
				.next().block();
		assertThat(done).isNotNull();
		verify(store).delete(any(String.class), any(String.class));
		verify(nativeAgent).clearStateCache(any(RuntimeContext.class));
	}

	@Test
	@SuppressWarnings("unchecked")
	void downstreamCancellationOnlyCancelsTheSubscribedHandle() throws Exception {
		var wrapper = agent(Flux.concat(Flux.just(new TextBlockDeltaEvent("reply", "block", "partial")),
				Flux.never())).build();
		var action = wrapper.asNode().actionFactory().apply(CompileConfig.builder().build());
		var result = action.apply(new OverAllState(Map.of("input", "task")), RunnableConfig.builder().build()).get();
		var stream = (Flux<GraphResponse<NodeOutput>>) result.get("messages");
		assertThat(stream.take(1).blockLast().isDone()).isFalse();
		assertThat(handle.get().status()).isEqualTo(AgentRun.Status.CANCELLED);
		verify(nativeAgent).clearStateCache(any(RuntimeContext.class));
		assertThat(subscriptions).hasValue(1);
	}

	@Test
	void stagesSerialWritesAndIsolatesParallelWrites() {
		var state = new OverAllState(Map.of("order", "A"));
		var config = RunnableConfig.builder().build();
		var tools = new AgentScopeToolState(state, config, "answer",
				Map.of("total", (left, right) -> (int) left + (int) right));
		var a = tools.get(ToolContext.class);
		var b = tools.get(ToolContext.class);
		ToolContextHelper.getStateForUpdate(a).orElseThrow().put("total", 2);
		ToolContextHelper.getStateForUpdate(b).orElseThrow().put("total", 3);
		assertThat(AgentScopeToolState.staged(b)).isEmpty();
		assertThat(tools.finishRound()).containsExactlyEntriesOf(Map.of("total", 5));
		assertThat(AgentScopeToolState.staged(tools.get(ToolContext.class))).containsEntry("total", 5);
		assertThat(state.value("total")).isEmpty();
		for (String key : List.of("answer", "messages", "_agentscope_selected", RoutingNode.selectionKey("router"))) {
			var reserved = new AgentScopeToolState(state, config, "answer", Map.of());
			ToolContextHelper.getStateForUpdate(reserved.get(ToolContext.class)).orElseThrow().put(key, 1);
			assertThatThrownBy(reserved::finishRound).hasMessageContaining("Reserved tool update key " + key);
		}
		String key = "duplicate";
		var conflict = new AgentScopeToolState(state, config, "answer", Map.of());
		ToolContextHelper.getStateForUpdate(conflict.get(ToolContext.class)).orElseThrow().put(key, 1);
		ToolContextHelper.getStateForUpdate(conflict.get(ToolContext.class)).orElseThrow().put(key, 2);
		assertThatThrownBy(conflict::finishRound).hasMessageContaining(key);
	}

}
