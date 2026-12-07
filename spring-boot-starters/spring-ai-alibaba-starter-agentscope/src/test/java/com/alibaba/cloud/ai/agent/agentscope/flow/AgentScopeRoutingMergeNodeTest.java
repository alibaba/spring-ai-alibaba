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
package com.alibaba.cloud.ai.agent.agentscope.flow;

import java.util.List;
import java.util.Map;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.agent.BaseAgent;
import com.alibaba.cloud.ai.graph.agent.flow.node.RoutingMergeNode;
import com.alibaba.cloud.ai.graph.agent.flow.node.RoutingNode;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.Model;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AgentScopeRoutingMergeNodeTest {

	@Test
	void returnsSingleRoutedResultWithoutResynthesis() throws Exception {
		Model model = mock(Model.class);
		BaseAgent subAgent = mock(BaseAgent.class);
		when(subAgent.getOutputKey()).thenReturn("writer_output");
		when(subAgent.name()).thenReturn("writer_agent");

		OverAllState state = new OverAllState();
		state.updateState(Map.of(
				"messages", List.of(new AssistantMessage("original question")),
				"writer_output", new AssistantMessage("final single answer")
		));

		AgentScopeRoutingMergeNode node = new AgentScopeRoutingMergeNode(model, List.of(subAgent));

		Map<String, Object> result = node.apply(state);

		assertEquals("final single answer", result.get("merged_result"));
	}

	@Test
	void onlySelectedAgentsAreMerged() throws Exception {
		Model model = mock(Model.class);
		BaseAgent agentA = mock(BaseAgent.class);
		when(agentA.name()).thenReturn("a");
		when(agentA.getOutputKey()).thenReturn("a_out");
		BaseAgent agentB = mock(BaseAgent.class);
		when(agentB.name()).thenReturn("b");
		when(agentB.getOutputKey()).thenReturn("b_out");

		OverAllState state = new OverAllState();
		state.updateState(Map.of(
				"a_out", "A answer",
				"b_out", "B answer",
				RoutingNode.selectionKey("root"), List.of("a")));

		AgentScopeRoutingMergeNode node = new AgentScopeRoutingMergeNode(model, List.of(agentA, agentB),
				RoutingMergeNode.DEFAULT_MERGED_OUTPUT_KEY, RoutingNode.selectionKey("root"));

		Map<String, Object> result = node.apply(state);

		assertEquals("A answer", result.get("merged_result"));
		verifyNoInteractions(model);
	}

	@Test
	@SuppressWarnings("unchecked")
	void originalQueryIsLastUserMessage() throws Exception {
		Model model = mock(Model.class);
		when(model.getModelName()).thenReturn("test-model");
		when(model.stream(any(), any(), any())).thenReturn(Flux.just(
				ChatResponse.builder().content(List.of(TextBlock.builder().text("merged answer").build())).build()));

		BaseAgent agentA = mock(BaseAgent.class);
		when(agentA.name()).thenReturn("a");
		when(agentA.getOutputKey()).thenReturn("a_out");
		BaseAgent agentB = mock(BaseAgent.class);
		when(agentB.name()).thenReturn("b");
		when(agentB.getOutputKey()).thenReturn("b_out");

		OverAllState state = new OverAllState();
		state.updateState(Map.of(
				"messages", List.of(new UserMessage("q"), new AssistantMessage("x")),
				"a_out", "A answer",
				"b_out", "B answer",
				RoutingNode.selectionKey("root"), List.of("a", "b")));

		AgentScopeRoutingMergeNode node = new AgentScopeRoutingMergeNode(model, List.of(agentA, agentB),
				RoutingMergeNode.DEFAULT_MERGED_OUTPUT_KEY, RoutingNode.selectionKey("root"));

		node.apply(state);

		ArgumentCaptor<List<Msg>> msgsCaptor = ArgumentCaptor.forClass(List.class);
		verify(model).stream(msgsCaptor.capture(), any(), any());
		String systemPrompt = msgsCaptor.getValue().stream()
				.filter(m -> m.getRole() == MsgRole.SYSTEM)
				.map(Msg::getTextContent)
				.findFirst()
				.orElse("");
		assertTrue(systemPrompt.contains("\"q\""), "System prompt should contain user query 'q', got: " + systemPrompt);
		assertFalse(systemPrompt.contains("\"x\""),
				"System prompt should not contain assistant reply 'x', got: " + systemPrompt);
	}
}
