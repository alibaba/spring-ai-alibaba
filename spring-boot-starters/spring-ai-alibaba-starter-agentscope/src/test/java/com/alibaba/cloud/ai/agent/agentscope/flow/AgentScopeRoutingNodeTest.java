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
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.MultiCommand;
import com.alibaba.cloud.ai.graph.agent.Agent;
import com.alibaba.cloud.ai.graph.agent.flow.node.RoutingNode;
import io.agentscope.core.model.Model;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentScopeRoutingNodeTest {

	@Test
	void fallsBackWhenRoutingFails() throws Exception {
		AgentScopeRoutingAgent root = mock(AgentScopeRoutingAgent.class);
		when(root.name()).thenReturn("root");
		when(root.getFallbackAgent()).thenReturn("writer");
		when(root.getInstruction()).thenReturn(null);

		Agent writer = mock(Agent.class);
		when(writer.name()).thenReturn("writer");

		Model model = mock(Model.class);
		when(model.getModelName()).thenReturn("test-model");
		when(model.stream(any(), any(), any())).thenReturn(Flux.error(new RuntimeException("model failure")));

		OverAllState state = new OverAllState();
		state.updateState(Map.of("input", "hello"));

		AgentScopeRoutingNode node = new AgentScopeRoutingNode(model, root, List.of(writer), null);
		MultiCommand result = node.apply(state, RunnableConfig.builder().build());

		assertEquals(List.of("writer"), result.gotoNodes());
		assertEquals("hello", result.update().get("writer_input"));
		assertEquals(List.of("writer"), result.update().get(RoutingNode.selectionKey("root")));
	}

	@Test
	void rethrowsWhenNoFallback() {
		AgentScopeRoutingAgent root = mock(AgentScopeRoutingAgent.class);
		when(root.name()).thenReturn("root");
		when(root.getFallbackAgent()).thenReturn(null);
		when(root.getInstruction()).thenReturn(null);

		Agent writer = mock(Agent.class);
		when(writer.name()).thenReturn("writer");

		Model model = mock(Model.class);
		when(model.getModelName()).thenReturn("test-model");
		when(model.stream(any(), any(), any())).thenReturn(Flux.error(new RuntimeException("model failure")));

		OverAllState state = new OverAllState();
		state.updateState(Map.of("input", "hello"));

		AgentScopeRoutingNode node = new AgentScopeRoutingNode(model, root, List.of(writer), null);
		assertThrows(RuntimeException.class, () -> node.apply(state, RunnableConfig.builder().build()));
	}

}
