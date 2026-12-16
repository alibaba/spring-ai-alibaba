/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.alibaba.cloud.ai.graph.agent.flow;

import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.agent.BaseAgent;
import com.alibaba.cloud.ai.graph.agent.flow.agent.ParallelAgent;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.internal.node.Node;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@code ParallelAgent} validates output keys of every
 * {@link BaseAgent} sub-agent, not only {@code ReactAgent} ones. Non-React
 * sub-agents such as {@code A2aRemoteAgent} default to the output key
 * {@code "output"}, so two default A2A sub-agents would silently overwrite each
 * other's result if the validation kept skipping them.
 */
class ParallelAgentOutputKeyValidationTest {

	@Test
	void duplicateOutputKeysOfNonReactSubAgentsAreRejected() {
		List<com.alibaba.cloud.ai.graph.agent.Agent> subAgents = List.of(new StubAgent("stub-a", "output"),
				new StubAgent("stub-b", "output"));

		IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
				() -> ParallelAgent.builder()
					.name("duplicate_non_react_keys")
					.description("duplicate keys of non-React sub-agents")
					.subAgents(subAgents)
					.build());

		String message = exception.getMessage();
		assertTrue(message.contains("Duplicate output keys found among sub-agents: [output]"),
				"expected the duplicate key to be reported, but got: " + message);
		assertTrue(message.contains("Each sub-agent must have a unique output key"),
				"expected the requirement to be explained, but got: " + message);
	}

	@Test
	void uniqueOutputKeysOfNonReactSubAgentsAreAccepted() throws GraphStateException {
		ParallelAgent agent = ParallelAgent.builder()
			.name("unique_non_react_keys")
			.description("unique keys of non-React sub-agents")
			.subAgents(List.of(new StubAgent("stub-a", "result_a"), new StubAgent("stub-b", "result_b")))
			.build();

		assertNotNull(agent);
		assertEquals("unique_non_react_keys", agent.name());
	}

	@Test
	void nullOutputKeysOfNonReactSubAgentsAreIgnored() throws GraphStateException {
		ParallelAgent agent = ParallelAgent.builder()
			.name("null_keys")
			.description("sub-agents without explicit output keys")
			.subAgents(List.of(new StubAgent("stub-a", null), new StubAgent("stub-b", null)))
			.build();

		assertNotNull(agent);
		assertEquals("null_keys", agent.name());
	}

	@Test
	void duplicateOutputKeysReportEveryCollidingSubAgent() {
		List<com.alibaba.cloud.ai.graph.agent.Agent> subAgents = List.of(new StubAgent("stub-a", "output"),
				new StubAgent("stub-c", "result_c"), new StubAgent("stub-b", "output"));

		IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
				() -> ParallelAgent.builder()
					.name("duplicate_agents_reported")
					.description("duplicate keys name the colliding sub-agents")
					.subAgents(subAgents)
					.build());

		String message = exception.getMessage();
		assertTrue(message.contains("Duplicate output keys found among sub-agents: [output]"),
				"expected the duplicate key to be reported, but got: " + message);
		assertTrue(message.contains("shared by: output -> stub-a, stub-b"),
				"expected the colliding sub-agents to be named in order, but got: " + message);
		assertFalse(message.contains("stub-c"),
				"expected non-colliding sub-agents to be left out, but got: " + message);
	}

	/**
	 * Minimal {@link BaseAgent} that never touches a model or a graph.
	 */
	private static final class StubAgent extends BaseAgent {

		private StubAgent(String name, String outputKey) {
			super(name, "stub agent", false, false, outputKey, new ReplaceStrategy());
		}

		@Override
		public Node asNode(boolean includeContents, boolean returnReasoningContents) {
			throw new UnsupportedOperationException("stub agent is only used for builder validation");
		}

		@Override
		protected StateGraph initGraph() {
			throw new UnsupportedOperationException("stub agent is only used for builder validation");
		}

	}

}
